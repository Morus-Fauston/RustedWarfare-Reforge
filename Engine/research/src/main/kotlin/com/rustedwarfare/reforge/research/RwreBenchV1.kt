package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.ai.BasicAiControllerFactory
import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import com.rustedwarfare.reforge.core.ai.NoOpAiController
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.AttackAction
import com.rustedwarfare.reforge.core.sim.AttackMoveAction
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MaintenanceContract
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.security.MessageDigest

/** Benchmark tier inside `RWRE-Bench v1` (`ADR-024 §2.4` / `ENG-P027-009`). */
enum class RwreBenchTier {
    NAV_BENCH,
    MICRO_BENCH,
    MACRO_BENCH,
}

/** Frozen built-in opponent policies shipped with `RWRE-Bench v1` (zero external asset dependency). */
enum class RwreBaselineBot {
    IDLE,
    RANDOM_LEGAL,
    SCRIPTED_RUSH,
    REFORGE_BASIC_EASY,
    REFORGE_BASIC_NORMAL,
    REFORGE_BASIC_HARD,
    ;

    fun createController(): AiController = when (this) {
        IDLE -> NoOpAiController
        RANDOM_LEGAL -> RandomLegalBaselineBot()
        SCRIPTED_RUSH -> ScriptedRushBaselineBot()
        REFORGE_BASIC_EASY -> BasicAiControllerFactory.create(BasicAiDifficulty.EASY)
        REFORGE_BASIC_NORMAL -> BasicAiControllerFactory.create(BasicAiDifficulty.NORMAL)
        REFORGE_BASIC_HARD -> BasicAiControllerFactory.create(BasicAiDifficulty.HARD)
    }

    companion object {
        fun parse(raw: String?): RwreBaselineBot {
            if (raw.isNullOrBlank()) return IDLE
            val norm = raw.trim().uppercase().replace('-', '_')
            return entries.firstOrNull { it.name == norm }
                ?: throw IllegalArgumentException(
                    "Unknown RWRE baseline bot '$raw'; valid values: ${entries.joinToString(", ") { it.name }}",
                )
        }
    }
}

/** Public descriptor for one scenario in `RWRE-Bench v1`. */
data class RwreBenchScenarioSpec(
    val scenarioId: String,
    val tier: RwreBenchTier,
    val title: String,
    val mapWidthTiles: Int,
    val mapHeightTiles: Int,
    val defaultMaxSteps: Int,
    val supportsFogOfWar: Boolean,
    val defaultOpponent: RwreBaselineBot,
)

/**
 * 100% pure self-owned Apache-2.0 benchmark suite (`RWRE-Bench v1`) backed exclusively by the
 * built-in `reforge:core` pack and procedural maps (`ADR-024 §2.4` / `ENG-P027-009`).
 *
 * Requires zero original game APK or commercial assets and produces deterministic scenarios across
 * all three RTS research tiers: `Nav-Bench`, `Micro-Bench`, and `Macro-Bench`.
 */
object RwreBenchV1 {
    const val NAV_DUAL_GATE = "rwre-nav-dual-gate-v1"
    const val NAV_ISLAND_CHANNEL = "rwre-nav-island-channel-v1"
    const val MICRO_TANK_SKIRMISH = "rwre-micro-tank-skirmish-v1"
    const val MICRO_COMBINED_ARMS = "rwre-micro-combined-arms-v1"
    const val MACRO_LAND_DUEL = "rwre-macro-land-duel-v1"
    const val MACRO_ISLAND_DUEL = "rwre-macro-island-duel-v1"

    private val corePack: Pair<Map<String, UnitDefinition>, MaintenanceContract> by lazy {
        val pack = when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> error("Failed to load built-in reforge:core pack: ${loaded.error}")
        }
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(pack.units)
        val prices = requiredIds.associateWith { id ->
            val def = pack.units.getValue(id)
            def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 1000L
        }
        pack.units to MaintenanceContract(prices)
    }

    val scenarios: List<RwreBenchScenarioSpec> = listOf(
        RwreBenchScenarioSpec(
            scenarioId = NAV_DUAL_GATE,
            tier = RwreBenchTier.NAV_BENCH,
            title = "Dual-Gate Fleet Split Navigation (24 Tanks)",
            mapWidthTiles = 48,
            mapHeightTiles = 32,
            defaultMaxSteps = 600,
            supportsFogOfWar = false,
            defaultOpponent = RwreBaselineBot.IDLE,
        ),
        RwreBenchScenarioSpec(
            scenarioId = NAV_ISLAND_CHANNEL,
            tier = RwreBenchTier.NAV_BENCH,
            title = "Island Strait Naval Maneuver (16 Vessels)",
            mapWidthTiles = 52,
            mapHeightTiles = 36,
            defaultMaxSteps = 600,
            supportsFogOfWar = false,
            defaultOpponent = RwreBaselineBot.IDLE,
        ),
        RwreBenchScenarioSpec(
            scenarioId = MICRO_TANK_SKIRMISH,
            tier = RwreBenchTier.MICRO_BENCH,
            title = "Symmetric 8v8 Armored Skirmish Micro",
            mapWidthTiles = 44,
            mapHeightTiles = 32,
            defaultMaxSteps = 900,
            supportsFogOfWar = true,
            defaultOpponent = RwreBaselineBot.SCRIPTED_RUSH,
        ),
        RwreBenchScenarioSpec(
            scenarioId = MICRO_COMBINED_ARMS,
            tier = RwreBenchTier.MICRO_BENCH,
            title = "Combined-Arms Ford Crossing Micro",
            mapWidthTiles = 48,
            mapHeightTiles = 34,
            defaultMaxSteps = 900,
            supportsFogOfWar = true,
            defaultOpponent = RwreBaselineBot.SCRIPTED_RUSH,
        ),
        RwreBenchScenarioSpec(
            scenarioId = MACRO_LAND_DUEL,
            tier = RwreBenchTier.MACRO_BENCH,
            title = "Symmetric Land Economy & Fog Macro Duel",
            mapWidthTiles = 48,
            mapHeightTiles = 36,
            defaultMaxSteps = 2400,
            supportsFogOfWar = true,
            defaultOpponent = RwreBaselineBot.REFORGE_BASIC_EASY,
        ),
        RwreBenchScenarioSpec(
            scenarioId = MACRO_ISLAND_DUEL,
            tier = RwreBenchTier.MACRO_BENCH,
            title = "Twin-Island Amphibious Fog Macro Duel",
            mapWidthTiles = 56,
            mapHeightTiles = 44,
            defaultMaxSteps = 2400,
            supportsFogOfWar = true,
            defaultOpponent = RwreBaselineBot.REFORGE_BASIC_EASY,
        ),
    )

    private val specsById: Map<String, RwreBenchScenarioSpec> = scenarios.associateBy { it.scenarioId }

    fun spec(scenarioId: String): RwreBenchScenarioSpec = specsById[scenarioId]
        ?: throw IllegalArgumentException(
            "Unknown RWRE-Bench v1 scenario '$scenarioId'; available: ${scenarios.joinToString(", ") { it.scenarioId }}",
        )

    fun buildScenario(
        scenarioId: String,
        seed: Int,
        agentControl: PlayerControl = PlayerControl.LOCAL,
        opponentControl: PlayerControl = PlayerControl.AI,
    ): Scenario = when (scenarioId) {
        NAV_DUAL_GATE -> buildNavDualGate(seed, agentControl, opponentControl)
        NAV_ISLAND_CHANNEL -> buildNavIslandChannel(seed, agentControl, opponentControl)
        MICRO_TANK_SKIRMISH -> buildMicroTankSkirmish(seed, agentControl, opponentControl)
        MICRO_COMBINED_ARMS -> buildMicroCombinedArms(seed, agentControl, opponentControl)
        MACRO_LAND_DUEL -> buildMacroLandDuel(seed, agentControl, opponentControl)
        MACRO_ISLAND_DUEL -> buildMacroIslandDuel(seed, agentControl, opponentControl)
        else -> throw IllegalArgumentException("Unknown RWRE-Bench v1 scenario '$scenarioId'")
    }

    internal fun buildProceduralMap(
        w: Int,
        h: Int,
        waterCells: Set<Pair<Int, Int>> = emptySet(),
        cliffCells: Set<Pair<Int, Int>> = emptySet(),
        resourcePools: Set<Pair<Int, Int>> = emptySet(),
    ): MapDefinition {
        val count = w * h
        val landBlocked = BooleanArray(count) { idx ->
            val c = (idx % w) to (idx / w)
            c in waterCells || c in cliffCells
        }
        val waterBlocked = BooleanArray(count) { idx ->
            val c = (idx % w) to (idx / w)
            c !in waterCells || c in cliffCells
        }
        val hoverBlocked = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) in cliffCells }
        val overCliffBlocked = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) in waterCells }
        val overCliffWaterBlocked = BooleanArray(count) { false }
        val poolFlags = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) in resourcePools }
        val bldBlocked = BooleanArray(count) { false }
        val waterFlags = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) in waterCells }
        val cliffFlags = BooleanArray(count) { idx -> ((idx % w) to (idx / w)) in cliffCells }
        val gids = IntArray(count) { idx ->
            val c = (idx % w) to (idx / w)
            when {
                c in cliffCells -> 3
                c in waterCells -> 2
                c in resourcePools -> 4
                else -> 1
            }
        }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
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

    private fun assembleScenario(
        scenarioId: String,
        map: MapDefinition,
        spawns: List<UnitSpawn>,
        seed: Int,
        agentControl: PlayerControl,
        opponentControl: PlayerControl,
        initialCredits: Long,
        fogOfWar: Boolean,
        winMode: MatchWinMode,
    ): Scenario {
        val (defs, maintenance) = corePack
        val sortedSpawns = spawns.sortedBy { it.unitId }
        val objIds = sortedSpawns.withIndex().associate { (i, u) -> u.unitId to (i + 1).toLong() }
        return Scenario(
            scenarioId = scenarioId,
            map = map,
            unitDefinitions = defs,
            players = listOf(
                Player("p1", agentControl, "team-1"),
                Player("p2", opponentControl, "team-2"),
            ),
            units = sortedSpawns,
            coordinateModel = CoordinateModel(
                "public.coordinate.v1",
                "2d",
                "x-right",
                "y-down",
                "top-left",
                "world-unit",
                "double",
                "ieee754-binary64",
            ),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = if (fogOfWar) {
                KnowledgeRules(
                    retention = TerrainRetention.MEMORY,
                    pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                    initialTerrainKnown = false,
                    shareAlliedVision = true,
                )
            } else {
                null
            },
            combatContract = CombatContract(
                worldSeed = seed,
                initialFrameCounter = -1,
                unitObjectIds = objIds,
                nextObjectId = (objIds.size + 1).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to initialCredits, "p2" to initialCredits)),
            maintenanceContract = maintenance,
            matchRulesContract = MatchRulesContract(winMode = winMode, incomeMultiplier = 1.0f),
        )
    }

    private fun buildNavDualGate(seed: Int, agentControl: PlayerControl, opponentControl: PlayerControl): Scenario {
        val cliffs = LinkedHashSet<Pair<Int, Int>>()
        // Vertical wall at x=23..24 with narrow north gate (y=8..10) and wide south gate (y=19..24)
        for (y in 0 until 32) {
            if (y in 8..10 || y in 19..24) continue
            cliffs.add(23 to y)
            cliffs.add(24 to y)
        }
        val map = buildProceduralMap(48, 32, cliffCells = cliffs)
        val spawns = ArrayList<UnitSpawn>(25)
        for (i in 0 until 24) {
            val col = i % 4
            val row = i / 4
            spawns.add(
                UnitSpawn(
                    unitId = "p1-tank-${i.toString().padStart(2, '0')}",
                    ownerPlayerId = "p1",
                    typeId = "c_tank",
                    position = Position(120.0 + col * 36.0, 140.0 + row * 48.0),
                    heading = 0.0,
                ),
            )
        }
        spawns.add(UnitSpawn("p2-beacon", "p2", "commandCenter", Position(860.0, 320.0), heading = 180.0))
        return assembleScenario(
            NAV_DUAL_GATE,
            map,
            spawns,
            seed,
            agentControl,
            opponentControl,
            initialCredits = 1_000L,
            fogOfWar = false,
            winMode = MatchWinMode.SANDBOX,
        )
    }

    private fun buildNavIslandChannel(seed: Int, agentControl: PlayerControl, opponentControl: PlayerControl): Scenario {
        val water = LinkedHashSet<Pair<Int, Int>>()
        for (y in 0 until 36) {
            for (x in 0 until 52) {
                val onIsland = x in 22..29 && y in 12..23
                if (!onIsland) water.add(x to y)
            }
        }
        val map = buildProceduralMap(52, 36, waterCells = water)
        val spawns = ArrayList<UnitSpawn>(17)
        for (i in 0 until 12) {
            val col = i % 3
            val row = i / 3
            spawns.add(
                UnitSpawn(
                    unitId = "p1-gunboat-${i.toString().padStart(2, '0')}",
                    ownerPlayerId = "p1",
                    typeId = "gunBoat",
                    position = Position(120.0 + col * 48.0, 180.0 + row * 72.0),
                    heading = 0.0,
                ),
            )
        }
        for (i in 0 until 4) {
            spawns.add(
                UnitSpawn(
                    unitId = "p1-mship-${i.toString().padStart(2, '0')}",
                    ownerPlayerId = "p1",
                    typeId = "missileShip",
                    position = Position(280.0, 180.0 + i * 90.0),
                    heading = 0.0,
                ),
            )
        }
        spawns.add(UnitSpawn("p2-buoy", "p2", "gunBoat", Position(940.0, 360.0), heading = 180.0))
        return assembleScenario(
            NAV_ISLAND_CHANNEL,
            map,
            spawns,
            seed,
            agentControl,
            opponentControl,
            initialCredits = 1_000L,
            fogOfWar = false,
            winMode = MatchWinMode.SANDBOX,
        )
    }

    private fun buildMicroTankSkirmish(seed: Int, agentControl: PlayerControl, opponentControl: PlayerControl): Scenario {
        val cliffs = LinkedHashSet<Pair<Int, Int>>()
        for (x in 20..23) {
            for (y in 13..18) cliffs.add(x to y)
        }
        val map = buildProceduralMap(44, 32, cliffCells = cliffs)
        val spawns = ArrayList<UnitSpawn>(16)
        for (i in 0 until 6) {
            spawns.add(UnitSpawn("p1-tank-$i", "p1", "c_tank", Position(180.0, 140.0 + i * 64.0), heading = 0.0))
            spawns.add(UnitSpawn("p2-tank-$i", "p2", "c_tank", Position(700.0, 140.0 + i * 64.0), heading = 180.0))
        }
        for (i in 0 until 2) {
            spawns.add(UnitSpawn("p1-heavy-$i", "p1", "heavyTank", Position(120.0, 220.0 + i * 180.0), heading = 0.0))
            spawns.add(UnitSpawn("p2-heavy-$i", "p2", "heavyTank", Position(760.0, 220.0 + i * 180.0), heading = 180.0))
        }
        return assembleScenario(
            MICRO_TANK_SKIRMISH,
            map,
            spawns,
            seed,
            agentControl,
            opponentControl,
            initialCredits = 500L,
            fogOfWar = true,
            winMode = MatchWinMode.ELIMINATION,
        )
    }

    private fun buildMicroCombinedArms(seed: Int, agentControl: PlayerControl, opponentControl: PlayerControl): Scenario {
        val water = LinkedHashSet<Pair<Int, Int>>()
        for (y in 0 until 34) {
            if (y in 7..12 || y in 21..26) continue // twin land crossings
            for (x in 22..25) water.add(x to y)
        }
        val map = buildProceduralMap(48, 34, waterCells = water)
        val spawns = ArrayList<UnitSpawn>(16)
        for (i in 0 until 4) {
            spawns.add(UnitSpawn("p1-tank-$i", "p1", "c_tank", Position(200.0, 160.0 + i * 96.0), heading = 0.0))
            spawns.add(UnitSpawn("p2-tank-$i", "p2", "c_tank", Position(760.0, 160.0 + i * 96.0), heading = 180.0))
        }
        for (i in 0 until 2) {
            spawns.add(UnitSpawn("p1-arty-$i", "p1", "c_artillery", Position(120.0, 200.0 + i * 240.0), heading = 0.0))
            spawns.add(UnitSpawn("p2-arty-$i", "p2", "c_artillery", Position(840.0, 200.0 + i * 240.0), heading = 180.0))
            spawns.add(UnitSpawn("p1-hover-$i", "p1", "hoverTank", Position(260.0, 260.0 + i * 140.0), heading = 0.0))
            spawns.add(UnitSpawn("p2-hover-$i", "p2", "hoverTank", Position(700.0, 260.0 + i * 140.0), heading = 180.0))
        }
        return assembleScenario(
            MICRO_COMBINED_ARMS,
            map,
            spawns,
            seed,
            agentControl,
            opponentControl,
            initialCredits = 500L,
            fogOfWar = true,
            winMode = MatchWinMode.ELIMINATION,
        )
    }

    private fun buildMacroLandDuel(seed: Int, agentControl: PlayerControl, opponentControl: PlayerControl): Scenario {
        val pools = setOf(6 to 10, 6 to 25, 16 to 18, 31 to 18, 41 to 10, 41 to 25)
        val map = buildProceduralMap(48, 36, resourcePools = pools)
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(180.0, 360.0), heading = 0.0),
            UnitSpawn("p1-lf", "p1", "landFactory", Position(250.0, 300.0), heading = 0.0),
            UnitSpawn("p1-builder", "p1", "builder", Position(160.0, 430.0), heading = 0.0),
            UnitSpawn("p1-tank-1", "p1", "c_tank", Position(300.0, 340.0), heading = 0.0),
            UnitSpawn("p1-tank-2", "p1", "c_tank", Position(300.0, 380.0), heading = 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(780.0, 360.0), heading = 180.0),
            UnitSpawn("p2-lf", "p2", "landFactory", Position(710.0, 300.0), heading = 180.0),
            UnitSpawn("p2-builder", "p2", "builder", Position(800.0, 430.0), heading = 180.0),
            UnitSpawn("p2-tank-1", "p2", "c_tank", Position(660.0, 340.0), heading = 180.0),
            UnitSpawn("p2-tank-2", "p2", "c_tank", Position(660.0, 380.0), heading = 180.0),
        )
        return assembleScenario(
            MACRO_LAND_DUEL,
            map,
            spawns,
            seed,
            agentControl,
            opponentControl,
            initialCredits = 2_500L,
            fogOfWar = true,
            winMode = MatchWinMode.STANDARD,
        )
    }

    private fun buildMacroIslandDuel(seed: Int, agentControl: PlayerControl, opponentControl: PlayerControl): Scenario {
        val water = LinkedHashSet<Pair<Int, Int>>()
        for (y in 0 until 44) {
            for (x in 0 until 56) {
                val westIsland = x in 2..20 && y in 4..39
                val eastIsland = x in 35..53 && y in 4..39
                if (!westIsland && !eastIsland) water.add(x to y)
            }
        }
        val pools = setOf(6 to 10, 6 to 33, 14 to 22, 41 to 22, 49 to 10, 49 to 33)
        val map = buildProceduralMap(56, 44, waterCells = water, resourcePools = pools)
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(200.0, 440.0), heading = 0.0),
            UnitSpawn("p1-builder", "p1", "builder", Position(180.0, 510.0), heading = 0.0),
            UnitSpawn("p1-hover-1", "p1", "hoverTank", Position(320.0, 420.0), heading = 0.0),
            UnitSpawn("p1-hover-2", "p1", "hoverTank", Position(320.0, 460.0), heading = 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(920.0, 440.0), heading = 180.0),
            UnitSpawn("p2-builder", "p2", "builder", Position(940.0, 510.0), heading = 180.0),
            UnitSpawn("p2-hover-1", "p2", "hoverTank", Position(800.0, 420.0), heading = 180.0),
            UnitSpawn("p2-hover-2", "p2", "hoverTank", Position(800.0, 460.0), heading = 180.0),
        )
        return assembleScenario(
            MACRO_ISLAND_DUEL,
            map,
            spawns,
            seed,
            agentControl,
            opponentControl,
            initialCredits = 3_000L,
            fogOfWar = true,
            winMode = MatchWinMode.STANDARD,
        )
    }
}

/** Deterministic random-legal baseline bot for `RWRE-Bench v1` (`ENG-P027-009`). */
internal class RandomLegalBaselineBot : AiController {
    override val id: String = "rwre-random-legal"
    private var ctx: AiMatchContext? = null
    private var prodSeq: Int = 0

    override fun onMatchStart(context: AiMatchContext) {
        ctx = context
        prodSeq = 0
    }

    override fun shouldRun(stepIndex: Long): Boolean = stepIndex % 30L == 0L

    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
        val match = ctx ?: return
        val rng = match.random
        val mapW = (match.rules.mapWidthTiles * match.rules.tileWidth).toDouble()
        val mapH = (match.rules.mapHeightTiles * match.rules.tileHeight).toDouble()
        val ownUnits = observation.units.filter { it.alive && it.ownerPlayerId == match.playerId }
        val visibleEnemies = observation.units.filter { it.alive && match.isHostile(it.ownerPlayerId) }
        val nextStep = observation.stepIndex + 1L

        for (u in ownUnits) {
            val def = match.unitDefinitions[u.typeId] ?: continue
            val prod = def.production
            if (prod != null) {
                val prodTypes = prod.unitTypeIds
                if (prodTypes.isNotEmpty() && rng.nextInt(3) == 0) {
                    val chosen = prodTypes[rng.nextInt(prodTypes.size)]
                    val nonce = deterministicHex32("${match.playerId}|${u.unitId}|${prodSeq++}|${observation.stepIndex}")
                    sink.submit(
                        ProduceAction(
                            actionId = sink.nextActionId("rnd-prod"),
                            actorPlayerId = match.playerId,
                            unitId = u.unitId,
                            productionTypeId = chosen,
                            unitNonce = nonce,
                            world = sink.world,
                            atStep = nextStep,
                        ),
                    )
                }
                continue
            }
            if (def.building != null || u.moveTarget != null) continue
            if (visibleEnemies.isNotEmpty() && rng.nextBoolean()) {
                val enemy = visibleEnemies[rng.nextInt(visibleEnemies.size)]
                sink.submit(
                    AttackAction(
                        actionId = sink.nextActionId("rnd-atk"),
                        actorPlayerId = match.playerId,
                        unitId = u.unitId,
                        targetUnitId = enemy.unitId,
                        world = sink.world,
                        atStep = nextStep,
                    ),
                )
            } else {
                val tx = 40.0 + rng.nextDouble() * (mapW - 80.0).coerceAtLeast(1.0)
                val ty = 40.0 + rng.nextDouble() * (mapH - 80.0).coerceAtLeast(1.0)
                sink.submit(
                    MoveAction(
                        actionId = sink.nextActionId("rnd-mv"),
                        actorPlayerId = match.playerId,
                        unitId = u.unitId,
                        target = Position(tx, ty),
                        world = sink.world,
                        atStep = nextStep,
                    ),
                )
            }
        }
    }

    override fun onMatchEnd() {
        ctx = null
    }

    private fun deterministicHex32(seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val out = CharArray(32)
        for (i in 0 until 16) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }
}

/** Deterministic scripted tank-rush baseline bot for `RWRE-Bench v1` (`ENG-P027-009`). */
internal class ScriptedRushBaselineBot : AiController {
    override val id: String = "rwre-scripted-rush"
    private var ctx: AiMatchContext? = null
    private var prodSeq: Int = 0

    override fun onMatchStart(context: AiMatchContext) {
        ctx = context
        prodSeq = 0
    }

    override fun shouldRun(stepIndex: Long): Boolean = stepIndex % 20L == 0L

    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
        val match = ctx ?: return
        val nextStep = observation.stepIndex + 1L
        val ownUnits = observation.units.filter { it.alive && it.ownerPlayerId == match.playerId }
        val visibleEnemies = observation.units.filter { it.alive && match.isHostile(it.ownerPlayerId) }

        val targetPos = visibleEnemies.firstOrNull()?.position
            ?: match.initialSpawnPointsByPlayer.entries
                .firstOrNull { (pid, pts) -> match.isHostile(pid) && pts.isNotEmpty() }
                ?.value
                ?.firstOrNull()
            ?: Position(
                match.rules.mapWidthTiles * match.rules.tileWidth * 0.5,
                match.rules.mapHeightTiles * match.rules.tileHeight * 0.5,
            )

        val idleCombatIds = ArrayList<String>()
        for (u in ownUnits) {
            val def = match.unitDefinitions[u.typeId] ?: continue
            val prod = def.production
            if (prod != null) {
                val chosen = prod.unitTypeIds.firstOrNull { it == "c_tank" }
                    ?: prod.unitTypeIds.firstOrNull()
                    ?: continue
                val queuedCount = observation.factoryQueues.firstOrNull { it.factoryId == u.unitId }?.items?.size ?: 0
                if (queuedCount < 2) {
                    val nonce = deterministicHex32("rush|${match.playerId}|${u.unitId}|${prodSeq++}")
                    sink.submit(
                        ProduceAction(
                            actionId = sink.nextActionId("rush-prod"),
                            actorPlayerId = match.playerId,
                            unitId = u.unitId,
                            productionTypeId = chosen,
                            unitNonce = nonce,
                            world = sink.world,
                            atStep = nextStep,
                        ),
                    )
                }
                continue
            }
            if (def.building != null || def.builder != null) continue
            if (u.moveTarget == null) {
                idleCombatIds.add(u.unitId)
            }
        }
        if (idleCombatIds.size >= 2) {
            sink.submitGroupAttackMove(idleCombatIds, targetPos, cohortEscort = false, append = false)
        } else if (idleCombatIds.size == 1) {
            sink.submit(
                AttackMoveAction(
                    actionId = sink.nextActionId("rush-amove"),
                    actorPlayerId = match.playerId,
                    unitId = idleCombatIds[0],
                    target = targetPos,
                    world = sink.world,
                    atStep = nextStep,
                ),
            )
        }
    }

    override fun onMatchEnd() {
        ctx = null
    }

    private fun deterministicHex32(seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val out = CharArray(32)
        for (i in 0 until 16) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }
}

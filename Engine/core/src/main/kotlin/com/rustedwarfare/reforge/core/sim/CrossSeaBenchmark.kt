package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.sim.benchmarks.UnitExhibitionGallery
import kotlin.math.abs

/** Procedural banks and three ore islands. Coordinates and initial forces use only built-in content. */
internal object CrossSeaBenchmark {
    private const val WIDTH = 270
    private const val HEIGHT = 80
    private const val ID = "cross-sea-3v3"
    private val rows = listOf(13, 40, 66)
    private val map by lazy { terrain() }

    val entry = ScenarioCatalogEntry(
        id = ID, displayName = "跨海混战 · Twin Coasts 3v3", category = ScenarioCategory.SANDBOX_PRESET,
        family = "cross-sea", group = "3v3", seed = ScenarioCatalog.DEFAULT_WORLD_SEED,
        description = "六席隔海对峙，争夺三座中途岛矿区。记忆迷雾，初始资金 4000。",
        defaultSteps = 36000, playerCount = 6, startingUnitCount = 126,
        buildMap = { map }, buildScenario = ::scenario,
    )

    private fun terrain(): MapDefinition {
        val w = WIDTH
        val h = HEIGHT
        val water = BooleanArray(w * h)
        val ore = BooleanArray(w * h)
        val ground = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val edge = minOf(x, w - 1 - x)
            val dy = rows.minOf { abs(it - y) }
            val bank = edge - (64 - dy / 2)
            val island = (abs(x - w / 2) + 2 * dy) - 15
            val shore = minOf(bank, island)
            water[i] = shore > 0
            ore[i] = (dy == 0 && (edge == 15 || edge == 48 || x == w / 2)) ||
                (dy == 9 && (edge == 27 || edge == 53))
            when {
                shore < -3 -> 1
                shore <= 0 -> 2
                shore <= 3 -> 3
                else -> 4
            }
        }
        val open = BlockingGrid(w, h, BooleanArray(w * h))
        return MapDefinition(
            widthTiles = w, heightTiles = h, tileWidth = 20, tileHeight = 20,
            tileSets = UnitExhibitionGallery.biomeTileSets(), groundGids = ground,
            blocking = BlockingGrid(w, h, water), waterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { !water[it] }),
            hoverBlockingOverride = open, overCliffBlockingOverride = open, overCliffWaterBlockingOverride = open,
            waterCellsOverride = water, nativeLiquidCellsOverride = water, resourcePoolsOverride = ore,
            visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, ground)),
        )
    }

    private fun scenario(definitions: Map<String, UnitDefinition>): Scenario {
        val players = (1..6).map { Player("p$it", PlayerControl.AI, if (it % 2 == 1) "west" else "east") }
        val units = mutableListOf<UnitSpawn>()
        players.forEachIndexed { i, player ->
            val west = i % 2 == 0
            fun place(type: String, col: Int, offset: Int) {
                val x = if (west) col else WIDTH - 1 - col
                val pos = Position(20.0 * x + 10, 20.0 * (rows[i / 2] + offset) + 10)
                units += UnitSpawn("coast-${units.size}", player.playerId, type, pos, if (west) 0.0 else 180.0)
            }
            place("commandCenter", 28, 0)
            place("builder", 34, 0)
            place("landFactory", 38, -6)
            place("airFactory", 38, 6)
            place("seaFactory", 73, 0)
            place("builderShip", 80, 0)
            place("hovercraft", 58, 0)
            for (j in -2..2) {
                place("c_tank", 51, j * 3)
                place("gunBoat", 88, j * 4)
            }
            for (j in listOf(-1, 1)) {
                place("hoverTank", 53, j * 3)
                place("c_helicopter", 44, j * 4)
            }
        }
        return Scenario(
            scenarioId = ID, map = map, unitDefinitions = ScenarioCatalog.authenticPackDefinitions(definitions),
            players = players, units = units,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, true),
            combatContract = CombatContract(worldSeed = ScenarioCatalog.DEFAULT_WORLD_SEED.toInt(), initialFrameCounter = -1,
                unitObjectIds = units.mapIndexed { idx, u -> u.unitId to (idx + 100L) }.toMap(), nextObjectId = units.size + 200L),
            economyContract = EconomyContract(players.associate { it.playerId to 4000L }),
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1f),
        )
    }
}

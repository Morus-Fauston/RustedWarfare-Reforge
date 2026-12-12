package com.rustedwarfare.reforge.core.sim.benchmarks
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*

/**
 * Procedural benchmark maps and unit-spawn fixture builders extracted from [ScenarioCatalog].
 */
internal object ScenarioCatalogProceduralFixtures {
    fun proceduralWaterMap(w: Int, h: Int, waterBlocked: BooleanArray, tileWidth: Int = 20, tileHeight: Int = 20): MapDefinition {
        require(w > 0 && h > 0 && tileWidth > 0 && tileHeight > 0) { "Map dimensions must be positive: ${w}x${h}@${tileWidth}x${tileHeight}" }
        val ground = IntArray(w * h) { idx -> if (waterBlocked[idx]) 2 else 1 }
        val grid = BlockingGrid(w, h, waterBlocked)
        val waterCells = BooleanArray(w * h) { !waterBlocked[it] }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = tileWidth,
            tileHeight = tileHeight,
            tileSets = emptyList(),
            groundGids = ground,
            blocking = grid,
            waterBlockingOverride = grid,
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = waterCells,
        )
    }

    fun proceduralMap(w: Int, h: Int, blocked: BooleanArray, tileWidth: Int = 20, tileHeight: Int = 20): MapDefinition {
        require(w > 0 && h > 0 && tileWidth > 0 && tileHeight > 0) { "Map dimensions must be positive: ${w}x${h}@${tileWidth}x${tileHeight}" }
        val ground = IntArray(w * h) { idx -> if (blocked[idx]) 2 else 1 }
        return MapDefinition(w, h, tileWidth, tileHeight, emptyList(), ground, BlockingGrid(w, h, blocked))
    }

    fun buildRocksMap(): MapDefinition {
        val w = 74
        val h = 40
        val gates = listOf(Triple(24, 12, 23), Triple(34, 15, 20), Triple(44, 11, 25))
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else gates.any { (start, narrow, wide) ->
                x in start until (start + 2) && y != narrow && y !in wide until (wide + 6)
            }
        }
        return proceduralMap(w, h, blocked)
    }

    fun buildRocksScenario(id: String, definitions: Map<String, UnitDefinition>, mixed: Boolean): Scenario {
        val map = buildRocksMap()
        val units = (0 until 100).map { index ->
            val x = 420.0 - 36.0 * (index / 10)
            val y = 180.0 + 36.0 * (index % 10)
            val type = if (mixed && index % 4 == 3) "slow_heavy" else "c_tank"
            UnitSpawn(String.format("tank-%02d", index), "p1", type, Position(x, y), 90.0)
        }
        return ScenarioCatalog.baseScenario(id, map, definitions, units)
    }

    fun buildOpposedOpenMap(): MapDefinition {
        val w = 50; val h = 30
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        return proceduralMap(w, h, blocked)
    }

    fun buildOpposedOpenScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildOpposedOpenMap()
        val units = buildList {
            for (i in 0 until 25) {
                add(UnitSpawn(String.format("east-%02d", i), "p1", "c_tank",
                    Position(240.0 - (i / 5) * 28.0, 244.0 + (i % 5) * 28.0), 90.0))
            }
            for (i in 0 until 25) {
                add(UnitSpawn(String.format("west-%02d", i), "p2", "c_tank",
                    Position(760.0 + (i / 5) * 28.0, 244.0 + (i % 5) * 28.0), 270.0))
            }
        }
        return ScenarioCatalog.baseScenario(id, map, definitions, units)
    }

    fun buildOpposedCorridorMap(): MapDefinition {
        val w = 45; val h = 20
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else (x in 14..30) && (y !in 9..11)
        }
        return proceduralMap(w, h, blocked)
    }

    fun buildOpposedCorridorScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildOpposedCorridorMap()
        val units = buildList {
            for (i in 0 until 8) {
                add(UnitSpawn(String.format("ceast-%02d", i), "p1", "c_tank",
                    Position(220.0 - (i / 2) * 26.0, 192.0 + (i % 2) * 16.0), 90.0))
            }
            for (i in 0 until 8) {
                add(UnitSpawn(String.format("cwest-%02d", i), "p2", "c_tank",
                    Position(680.0 + (i / 2) * 26.0, 192.0 + (i % 2) * 16.0), 270.0))
            }
        }
        return ScenarioCatalog.baseScenario(id, map, definitions, units)
    }

    fun buildMixedOvertakeMap(): MapDefinition {
        val w = 44; val h = 22
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else (y < 6 || y > 15)
        }
        return proceduralMap(w, h, blocked)
    }

    fun buildMixedOvertakeScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildMixedOvertakeMap()
        val units = buildList {
            add(UnitSpawn("heavy-0", "p1", "slow_heavy", Position(340.0, 220.0), 90.0))
            add(UnitSpawn("heavy-1", "p1", "slow_heavy", Position(280.0, 190.0), 90.0))
            add(UnitSpawn("heavy-2", "p1", "slow_heavy", Position(280.0, 250.0), 90.0))
            for (i in 0 until 8) {
                add(UnitSpawn("scout-$i", "p1", "fast_scout", Position(190.0 - (i / 4) * 24.0, 185.0 + (i % 4) * 24.0), 90.0))
            }
        }
        return ScenarioCatalog.baseScenario(id, map, definitions, units)
    }

    fun buildNarrowBridgeMap(): MapDefinition {
        val w = 36; val h = 21
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else (x in 15..20) && (y != 10)
        }
        return proceduralMap(w, h, blocked)
    }

    fun buildNarrowBridgeYieldScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildNarrowBridgeMap()
        val units = listOf(
            UnitSpawn("east-0", "p1", "c_tank", Position(330.0, 210.0), 90.0),
            UnitSpawn("west-0", "p2", "c_tank", Position(440.0, 210.0), 270.0),
        )
        return ScenarioCatalog.baseScenario(id, map, definitions, units)
    }

    fun buildAirFlockMap(): MapDefinition {
        val w = 36; val h = 24
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        return proceduralMap(w, h, blocked)
    }

    fun buildAirFlockScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildAirFlockMap()
        val units = (0 until 16).map { i ->
            UnitSpawn("chopper-$i", "p1", "helicopter", Position(100.0 + (i / 4) * 34.0, 160.0 + (i % 4) * 34.0), 90.0)
        }
        return ScenarioCatalog.baseScenario(id, map, definitions, units)
    }

    fun buildOpen50Map(): MapDefinition {
        val w = 40; val h = 30
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        return proceduralMap(w, h, blocked)
    }

    fun buildOpen50Scenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildOpen50Map()
        val units = (0 until 50).map { i ->
            val col = i % 10; val row = i / 10
            UnitSpawn(String.format("u-%02d", i), "p1", "c_tank", Position(420.0 + col * 24.0, 260.0 + row * 24.0), 270.0)
        }
        return ScenarioCatalog.baseScenario(id, map, definitions, units)
    }

    fun buildCulDeSacMap(): MapDefinition {
        val w = 44; val h = 26
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else x >= 28 && (y < 11 || y > 14 || x > 37)
        }
        return proceduralMap(w, h, blocked)
    }

    fun buildCulDeSacScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildCulDeSacMap()
        val units = (0 until 100).map { i ->
            UnitSpawn(String.format("cds-%02d", i), "p1", "c_tank", Position(420.0 - (i / 10) * 24.0, 160.0 + (i % 10) * 22.0), 90.0)
        }
        return ScenarioCatalog.baseScenario(id, map, definitions, units)
    }

    fun buildCohortIslandNavalMap(): MapDefinition {
        val w = 56
        val h = 32
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else x in 20..35 && y in 9..28
        }
        return proceduralWaterMap(w, h, blocked)
    }

    fun buildCohortIslandNavalScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildCohortIslandNavalMap()
        val units = buildList {
            add(UnitSpawn("bs-0", "p1", "escort_battleship", Position(180.0, 480.0), 90.0))
            for (i in 0 until 6) {
                val col = i / 3
                val row = i % 3
                add(UnitSpawn("gb-$i", "p1", "escort_gunboat", Position(255.0 + col * 24.0, 456.0 + row * 24.0), 90.0))
            }
        }
        return ScenarioCatalog.baseScenario(id, map, definitions, units)
    }

    fun buildCohortVanguardMap(): MapDefinition {
        val w = 64
        val h = 24
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        return proceduralMap(w, h, blocked)
    }

    fun buildCohortVanguardScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildCohortVanguardMap()
        val units = buildList {
            for (i in 0 until 5) {
                add(UnitSpawn("light-$i", "p1", "fast_ranged_light", Position(310.0, 176.0 + i * 32.0), 90.0))
            }
            for (i in 0 until 5) {
                add(UnitSpawn("heavy-$i", "p1", "heavy_vanguard", Position(165.0, 140.0 + i * 50.0), 90.0))
            }
        }
        return ScenarioCatalog.baseScenario(id, map, definitions, units)
    }
}

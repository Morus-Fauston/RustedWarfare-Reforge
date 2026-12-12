package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import com.rustedwarfare.reforge.core.sim.benchmarks.*

/**
 * Dual-track large-scale navigation & crowd-crossing benchmark builder (`ENG-P026-003` / ADR-022 / Spec §3):
 *
 * - **Public Track**: Runs on our 100% self-owned `200×160` (`4000×3200 px`) Beach Landing topological mirror
 *   ([buildMirrorMap], paired with `maps/benchmarks/beach_landing_mirror.tmx`) and is exposed directly in
 *   the in-game「测试与沙盒」map picker for zero-friction real-GL inspection.
 * - **Local Steam Track**: Accepts any loaded `MapDefinition` (e.g., local read-only
 *   `[p2]Beach landing (2p) [by hxyy].tmx`) and adaptively places the exact same 500-unit naval fleet
 *   composition (480 circular fast craft + 20 retained capital capsules) on verified open-water cells
 *   outside the central island.
 */
object MassNavBeachLandingBenchmark {
    const val SCENE_ID_BENCH_A: String = "mass-nav-island-circumnav-500"
    const val SCENE_ID_BENCH_B: String = "mass-nav-bidirectional-crossing-500"

    const val WIDTH_TILES: Int = 200
    const val HEIGHT_TILES: Int = 160
    const val TILE_SIZE: Int = 20
    const val DEFAULT_STEPS_BENCH_A: Int = 3600
    const val DEFAULT_STEPS_BENCH_B: Int = 4200
    const val BENCH_B_ROUND_INTERVAL_STEPS: Long = 1400L

    /**
     * Exact 500-unit naval cohort:
     * - 480 circular regular craft (`340 gunBoat` + `140 missileShip`, retreated to circle in ENG-P026-001)
     * - 20 retained slender capital capsules (`16 battleShip` + `4 heavyBattleship`)
     */
    private val BENCH_A_QUOTAS: List<Pair<String, Int>> = listOf(
        "gunBoat" to 340,
        "missileShip" to 140,
        "battleShip" to 16,
        "heavyBattleship" to 4,
    )

    /** 250 units per shore (500 total) for Bench-B opposed bidirectional island crossing. */
    private val BENCH_B_PER_SHORE_QUOTAS: List<Pair<String, Int>> = listOf(
        "gunBoat" to 170,
        "missileShip" to 70,
        "battleShip" to 8,
        "heavyBattleship" to 2,
    )

    private val cachedMirrorMap: MapDefinition by lazy { buildMirrorMap() }

    /** Returns the lazily cached self-owned Beach Landing mirror map (zero per-step allocations). */
    fun mirrorMap(): MapDefinition = cachedMirrorMap

    /**
     * Builds the 100% self-owned `200×160` Beach Landing topological mirror map:
     * wide east/west maritime bays, a massive central island with sandy north/south beaches & central cliff spine,
     * north/south circumnavigation straits, and four small corner islets.
     */
    fun buildMirrorMap(): MapDefinition {
        val w = WIDTH_TILES
        val h = HEIGHT_TILES
        val total = w * h
        val groundGids = IntArray(total) { 4 } // deep water (biomeTileSets: 4=deepWater, 3=shallowWater, 2=sand, 1=grass, 5=cliff)
        val landBlocked = BooleanArray(total) { true }
        val waterBlocked = BooleanArray(total) { false }
        val hoverBlocked = BooleanArray(total) { false }
        val waterCells = BooleanArray(total) { true }

        fun setWater(c: Int, r: Int, shallow: Boolean) {
            if (c !in 0 until w || r !in 0 until h) return
            val i = r * w + c
            groundGids[i] = if (shallow) 3 else 4
            landBlocked[i] = true
            waterBlocked[i] = false
            hoverBlocked[i] = false
            waterCells[i] = true
        }

        fun setLand(c: Int, r: Int, sand: Boolean) {
            if (c !in 0 until w || r !in 0 until h) return
            val i = r * w + c
            groundGids[i] = if (sand) 2 else 1
            landBlocked[i] = false
            waterBlocked[i] = true
            hoverBlocked[i] = false
            waterCells[i] = false
        }

        fun setCliff(c: Int, r: Int) {
            if (c !in 0 until w || r !in 0 until h) return
            val i = r * w + c
            groundGids[i] = 5
            landBlocked[i] = true
            waterBlocked[i] = true
            hoverBlocked[i] = true
            waterCells[i] = false
        }

        // 1. Shallow water halo around central island
        for (r in 15..144) {
            for (c in 54..145) {
                setWater(c, r, shallow = true)
            }
        }

        // 2. Central island body (cols 58..141, rows 19..140) with beveled beach tips
        for (r in 19..140) {
            for (c in 58..141) {
                val dx = abs(c - 99.5)
                val dy = abs(r - 79.5)
                if (dy > 54.0 && dx > 34.0 - (dy - 54.0) * 1.6) continue
                val isBeach = c <= 62 || c >= 137 || r <= 24 || r >= 135
                setLand(c, r, sand = isBeach)
            }
        }

        // 3. Central mountain/cliff spine on island (with midland pass at rows 77..83)
        for (r in 36..123) {
            for (c in 74..125) {
                if (r in 77..83) continue
                if ((c < 78 || c > 121) && ((r / 6) % 2 == 0)) continue
                setCliff(c, r)
            }
        }

        // 4. Four small corner islets
        val islets = listOf(Triple(26, 26, 3), Triple(173, 26, 3), Triple(26, 133, 3), Triple(173, 133, 3))
        for ((cx, cy, rad) in islets) {
            for (r in (cy - rad - 1)..(cy + rad + 1)) {
                for (c in (cx - rad - 1)..(cx + rad + 1)) {
                    val d2 = (c - cx) * (c - cx) + (r - cy) * (r - cy)
                    when {
                        d2 <= rad * rad -> setLand(c, r, sand = d2 >= (rad - 1) * (rad - 1))
                        d2 <= (rad + 1) * (rad + 1) -> setWater(c, r, shallow = true)
                    }
                }
            }
        }

        val hoverGrid = BlockingGrid(w, h, hoverBlocked)
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = TILE_SIZE,
            tileHeight = TILE_SIZE,
            tileSets = UnitExhibitionGallery.biomeTileSets(),
            groundGids = groundGids,
            blocking = BlockingGrid(w, h, landBlocked),
            visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, groundGids)),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = hoverGrid,
            overCliffBlockingOverride = hoverGrid,
            overCliffWaterBlockingOverride = hoverGrid,
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = waterCells,
        )
    }

    private fun resolveUnitPlan(
        definitions: Map<String, UnitDefinition>,
        preferred: List<Pair<String, Int>>,
    ): Pair<List<Pair<String, Int>>, Boolean> {
        val allWaterPresent = preferred.all { (typeId, _) ->
            val def = definitions[typeId]
            def != null && def.movement.type == MovementType.WATER
        }
        if (allWaterPresent) return preferred to true
        val fallbackWater = definitions.values.firstOrNull { it.building == null && it.movement.type == MovementType.WATER }
        if (fallbackWater != null) {
            val total = preferred.sumOf { it.second }
            return listOf(fallbackWater.id to total) to true
        }
        val fallbackHover = definitions.values.firstOrNull { it.building == null && it.movement.type == MovementType.HOVER }
            ?: definitions["c_tank"]
            ?: definitions.values.first { it.building == null && it.movement.type != MovementType.NONE }
        val total = preferred.sumOf { it.second }
        return listOf(fallbackHover.id to total) to false
    }

    private fun isClearForUnit(
        map: MapDefinition,
        worldX: Double,
        worldY: Double,
        radius: Double,
        waterDomain: Boolean,
    ): Boolean {
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val margin = radius + 8.0
        val worldW = map.widthTiles * tw
        val worldH = map.heightTiles * th
        if (worldX < margin || worldX > worldW - margin || worldY < margin || worldY > worldH - margin) return false
        val cMin = floor((worldX - margin) / tw).toInt().coerceIn(0, map.widthTiles - 1)
        val cMax = ceil((worldX + margin) / tw).toInt().coerceIn(0, map.widthTiles - 1)
        val rMin = floor((worldY - margin) / th).toInt().coerceIn(0, map.heightTiles - 1)
        val rMax = ceil((worldY + margin) / th).toInt().coerceIn(0, map.heightTiles - 1)
        val grid = if (waterDomain) map.waterBlocking else map.hoverBlocking
        for (r in rMin..rMax) {
            for (c in cMin..cMax) {
                if (grid.isBlocked(c, r)) return false
            }
        }
        return true
    }

    private fun spawnFleetInBay(
        map: MapDefinition,
        definitions: Map<String, UnitDefinition>,
        plan: List<Pair<String, Int>>,
        waterDomain: Boolean,
        ownerId: String,
        idPrefix: String,
        colRange: IntRange,
        rowRange: IntRange,
        headingDeg: Double,
    ): List<UnitSpawn> {
        val spawns = ArrayList<UnitSpawn>(plan.sumOf { it.second })
        val placedPositions = ArrayList<Triple<Double, Double, Double>>(plan.sumOf { it.second })
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()

        // Sort largest units first so capital capsules get generous unobstructed berths before filling regular craft
        val expanded = buildList {
            for ((typeId, count) in plan) {
                val def = definitions.getValue(typeId)
                val clearance = maxOf(def.radius, def.movementCollision.boundingRadius)
                repeat(count) { add(typeId to clearance) }
            }
        }.sortedByDescending { it.second }

        var seq = 0
        for ((typeId, clearance) in expanded) {
            val stepTiles = if (clearance >= 30.0) 4 else 2
            var chosen: Position? = null
            var curRow = rowRange.first
            outer@ while (curRow <= rowRange.last) {
                var curCol = colRange.first
                while (curCol <= colRange.last) {
                    val wx = (curCol + 0.5) * tw
                    val wy = (curRow + 0.5) * th
                    if (isClearForUnit(map, wx, wy, clearance, waterDomain)) {
                        var overlaps = false
                        for ((px, py, pr) in placedPositions) {
                            val minSep = clearance + pr + 6.0
                            val dx = wx - px
                            val dy = wy - py
                            if (dx * dx + dy * dy < minSep * minSep) {
                                overlaps = true
                                break
                            }
                        }
                        if (!overlaps) {
                            chosen = Position(wx, wy)
                            break@outer
                        }
                    }
                    curCol += stepTiles
                }
                curRow += stepTiles
            }
            // Fallback finer 1-tile scan if dense bay ran tight
            if (chosen == null) {
                outerFine@ for (r in rowRange) {
                    for (c in colRange) {
                        val wx = (c + 0.5) * tw
                        val wy = (r + 0.5) * th
                        if (!isClearForUnit(map, wx, wy, clearance, waterDomain)) continue
                        var overlaps = false
                        for ((px, py, pr) in placedPositions) {
                            val minSep = clearance + pr + 2.0
                            val dx = wx - px
                            val dy = wy - py
                            if (dx * dx + dy * dy < minSep * minSep) {
                                overlaps = true
                                break
                            }
                        }
                        if (!overlaps) {
                            chosen = Position(wx, wy)
                            break@outerFine
                        }
                    }
                }
            }
            val pos = checkNotNull(chosen) {
                "Failed to place unit #$seq ($typeId, clearance=$clearance) in bay cols=$colRange rows=$rowRange on ${map.widthTiles}x${map.heightTiles} map"
            }
            placedPositions += Triple(pos.x, pos.y, clearance)
            spawns += UnitSpawn(
                unitId = "$idPrefix-${seq.toString().padStart(3, '0')}",
                ownerPlayerId = ownerId,
                typeId = typeId,
                position = pos,
                heading = headingDeg,
            )
            seq++
        }
        return spawns
    }

    /** Finds the nearest guaranteed clear water point around a normalized `(nx, ny)` map anchor. */
    fun findSafeWaterWaypoint(map: MapDefinition, nx: Double, ny: Double): Position {
        val targetCol = (nx * map.widthTiles).toInt().coerceIn(4, map.widthTiles - 5)
        val targetRow = (ny * map.heightTiles).toInt().coerceIn(4, map.heightTiles - 5)
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        for (rad in 0..24) {
            for (dr in -rad..rad) {
                for (dc in -rad..rad) {
                    if (abs(dr) != rad && abs(dc) != rad) continue
                    val c = targetCol + dc
                    val r = targetRow + dr
                    if (c !in 4 until (map.widthTiles - 4) || r !in 4 until (map.heightTiles - 4)) continue
                    val wx = (c + 0.5) * tw
                    val wy = (r + 0.5) * th
                    if (isClearForUnit(map, wx, wy, radius = 26.0, waterDomain = true)) {
                        return Position(wx, wy)
                    }
                }
            }
        }
        return Position((targetCol + 0.5) * tw, (targetRow + 0.5) * th)
    }

    fun buildBenchAScenario(
        definitions: Map<String, UnitDefinition>,
        map: MapDefinition = cachedMirrorMap,
    ): Scenario {
        val (plan, waterDomain) = resolveUnitPlan(definitions, BENCH_A_QUOTAS)
        val westCols = 5..(map.widthTiles * 0.25).toInt().coerceAtLeast(36)
        val bayRows = (map.heightTiles * 0.20).toInt()..(map.heightTiles * 0.80).toInt()
        val spawns = spawnFleetInBay(
            map = map,
            definitions = definitions,
            plan = plan,
            waterDomain = waterDomain,
            ownerId = "p1",
            idPrefix = "ba",
            colRange = westCols,
            rowRange = bayRows,
            headingDeg = 0.0,
        )
        return buildBaseScenario(
            scenarioId = SCENE_ID_BENCH_A,
            map = map,
            definitions = definitions,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "bench-ally"),
                Player("p2", PlayerControl.LOCAL, "bench-ally"),
            ),
            spawns = spawns,
        )
    }

    fun buildBenchBScenario(
        definitions: Map<String, UnitDefinition>,
        map: MapDefinition = cachedMirrorMap,
    ): Scenario {
        val (plan, waterDomain) = resolveUnitPlan(definitions, BENCH_B_PER_SHORE_QUOTAS)
        val westCols = 5..(map.widthTiles * 0.24).toInt().coerceAtLeast(34)
        val eastCols = (map.widthTiles * 0.76).toInt().coerceAtMost(map.widthTiles - 36)..(map.widthTiles - 6)
        val bayRows = (map.heightTiles * 0.22).toInt()..(map.heightTiles * 0.78).toInt()
        val westSpawns = spawnFleetInBay(
            map = map,
            definitions = definitions,
            plan = plan,
            waterDomain = waterDomain,
            ownerId = "p1",
            idPrefix = "west",
            colRange = westCols,
            rowRange = bayRows,
            headingDeg = 0.0,
        )
        val eastSpawns = spawnFleetInBay(
            map = map,
            definitions = definitions,
            plan = plan,
            waterDomain = waterDomain,
            ownerId = "p2",
            idPrefix = "east",
            colRange = eastCols,
            rowRange = bayRows,
            headingDeg = 180.0,
        )
        return buildBaseScenario(
            scenarioId = SCENE_ID_BENCH_B,
            map = map,
            definitions = definitions,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "bench-ally"),
                Player("p2", PlayerControl.LOCAL, "bench-ally"),
            ),
            spawns = westSpawns + eastSpawns,
        )
    }

    private fun buildBaseScenario(
        scenarioId: String,
        map: MapDefinition,
        definitions: Map<String, UnitDefinition>,
        players: List<Player>,
        spawns: List<UnitSpawn>,
    ): Scenario {
        return Scenario(
            scenarioId = scenarioId,
            map = map,
            unitDefinitions = definitions,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = 2026003,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, u -> u.unitId to (idx + 100L) }.toMap(),
                nextObjectId = spawns.size + 200L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 10_000L }),
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX, incomeMultiplier = 1f),
        )
    }

    private fun submitFleetGroupMove(
        ctx: SimulationContext,
        playerId: String,
        unitIds: List<String>,
        target: Position,
        append: Boolean,
        tag: String,
    ) {
        if (unitIds.isEmpty()) return
        val group = ctx.requestGroupMove(playerId, unitIds, target, cohortEscort = false)
        for (id in unitIds) {
            val action = MoveAction("$tag-$id", playerId, id, target, ctx.world, append = append)
            val res = if (group != null) {
                ctx.submitGroupMove(action, group)
            } else {
                ctx.submit(action)
            }
            check(res is ActionResult.Accepted) { "Benchmark move rejected for $playerId/$id ($tag): $res" }
        }
    }

    /**
     * Bench-A orders: full 500-unit clockwise island circumnavigation loop
     * (West Bay -> North Strait -> East Bay -> South Strait -> West Bay).
     * Filters strictly to live, uncarried, unattached benchmark fleet hulls (`ba-*`) so player-deployed
     * buildings or extra sandbox units never trigger `ActionResult.Rejected` during live auto-reissue.
     */
    fun issueBenchAOrders(ctx: SimulationContext, map: MapDefinition? = null, lapTag: String = "lap0") {
        val resolvedMap = map ?: cachedMirrorMap
        val ids = ctx.observe().units
            .filter {
                it.alive &&
                    it.carriedBy == null &&
                    it.attachment == null &&
                    it.ownerPlayerId == "p1" &&
                    it.unitId.startsWith("ba-")
            }
            .map { it.unitId }
        val northPass = findSafeWaterWaypoint(resolvedMap, 0.50, 0.06)
        val eastBay = findSafeWaterWaypoint(resolvedMap, 0.88, 0.50)
        val southPass = findSafeWaterWaypoint(resolvedMap, 0.50, 0.94)
        val westBay = findSafeWaterWaypoint(resolvedMap, 0.12, 0.50)
        submitFleetGroupMove(ctx, "p1", ids, northPass, append = false, tag = "ba-$lapTag-leg1-north")
        submitFleetGroupMove(ctx, "p1", ids, eastBay, append = true, tag = "ba-$lapTag-leg2-east")
        submitFleetGroupMove(ctx, "p1", ids, southPass, append = true, tag = "ba-$lapTag-leg3-south")
        submitFleetGroupMove(ctx, "p1", ids, westBay, append = true, tag = "ba-$lapTag-leg4-west")
    }

    fun onBenchAStep(ctx: SimulationContext, step: Long, map: MapDefinition? = null) {
        // O(1) zero-allocation early return on non-reissue ticks; re-enqueue every 2,400 steps.
        if (step <= 0L || step % 2400L != 0L) return
        issueBenchAOrders(ctx, map, lapTag = "lap${step / 2400L}")
    }

    /**
     * Bench-B orders: 250 West vs 250 East opposed bidirectional crossing across the north & south island straits.
     * Filters strictly to live, uncarried, unattached benchmark fleet hulls (`west-*` / `east-*`).
     */
    fun issueBenchBOrders(
        ctx: SimulationContext,
        map: MapDefinition? = null,
        reverse: Boolean = false,
        roundTag: String = "r0",
    ) {
        val resolvedMap = map ?: cachedMirrorMap
        val units = ctx.observe().units
        val p1Ids = units
            .filter {
                it.alive &&
                    it.carriedBy == null &&
                    it.attachment == null &&
                    it.ownerPlayerId == "p1" &&
                    it.unitId.startsWith("west-")
            }
            .map { it.unitId }
        val p2Ids = units
            .filter {
                it.alive &&
                    it.carriedBy == null &&
                    it.attachment == null &&
                    it.ownerPlayerId == "p2" &&
                    it.unitId.startsWith("east-")
            }
            .map { it.unitId }
        val eastBay = findSafeWaterWaypoint(resolvedMap, 0.87, 0.50)
        val westBay = findSafeWaterWaypoint(resolvedMap, 0.13, 0.50)
        val p1Target = if (reverse) westBay else eastBay
        val p2Target = if (reverse) eastBay else westBay
        submitFleetGroupMove(ctx, "p1", p1Ids, p1Target, append = false, tag = "bb-$roundTag-p1")
        submitFleetGroupMove(ctx, "p2", p2Ids, p2Target, append = false, tag = "bb-$roundTag-p2")
    }

    fun onBenchBStep(ctx: SimulationContext, step: Long, map: MapDefinition? = null) {
        // O(1) zero-allocation early return on non-reissue ticks; flip crossing direction every 1,400 steps.
        if (step <= 0L || step % BENCH_B_ROUND_INTERVAL_STEPS != 0L) return
        val round = (step / BENCH_B_ROUND_INTERVAL_STEPS).toInt()
        val reverse = (round % 2 == 1)
        issueBenchBOrders(ctx, map, reverse = reverse, roundTag = "r$round")
    }
}

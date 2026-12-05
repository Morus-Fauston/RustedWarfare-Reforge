package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import com.rustedwarfare.reforge.core.sim.MapBounds
import com.rustedwarfare.reforge.core.sim.MutableUnit

import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Single authoritative & authorized safe-escape rule for units that overlap their parent factory
 * or a newly placed building footprint (ADR-006 / ADR-016 / ENG-P017-004 / ENG-P017-006).
 *
 * Uses O(1) local spatial/tile queries against [DynamicBuildingGrid] with zero unit-ID whitelists.
 */
internal object BuildingOverlapEscape {

    /**
     * Returns true when [unit]'s center currently occupies a dynamic building cell that is passable
     * on underlying hard ground [baseMap], permitting turn/heading escape without penetrating hard ground.
     */
    fun isCenterEscapingBuildingCell(
        unit: MutableUnit,
        baseMap: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        movementType: MovementType,
    ): Boolean {
        if (unit.birthRemaining > 0f || buildingTerrain == null) return false
        val col = MapBounds.cell(unit.position.x, baseMap.tileWidth, baseMap.widthTiles)
        val row = MapBounds.cell(unit.position.y, baseMap.tileHeight, baseMap.heightTiles)
        if (col !in 0 until baseMap.widthTiles || row !in 0 until baseMap.heightTiles) return false
        if (!buildingTerrain.isBuildingCell(col, row)) return false
        return buildingTerrain.collisionMap.blockingFor(movementType).isBlocked(col, row) &&
            !baseMap.blockingFor(movementType).isBlocked(col, row)
    }

    /**
     * Returns the subset of [ownerBuildings] cells belonging to live buildings that [unit]'s circular
     * terrain hull ALREADY overlaps at [unit.position] (when its center cell is not itself inside
     * [ownerBuildings]), so planning/avoidance does not trap the unit on its own overlapping edge.
     */
    fun overlappedAuthorizedBuildingCells(
        unit: MutableUnit,
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        spatialIndex: WorldSpatialIndex,
        units: Map<String, MutableUnit>,
        ownerBuildings: Set<Pair<Int, Int>>,
    ): Set<Pair<Int, Int>> {
        if (ownerBuildings.isEmpty() || buildingTerrain == null) return emptySet()
        val shape = UnitLocomotion.terrainHull(unit, map) ?: return emptySet()
        val reach = shape.boundingRadius
        if (reach <= 0.0) return emptySet()
        val pos = unit.position
        if (!touchesAnyBuildingTile(pos, reach, map, buildingTerrain)) return emptySet()

        var excluded: HashSet<Pair<Int, Int>>? = null
        forEachNearbyLiveBuilding(pos, reach, map, buildingTerrain, spatialIndex, units) { buildingUnit ->
            val building = checkNotNull(buildingUnit.definition.building)
            val fp = buildingTerrain.footprintCells(map, buildingUnit.position, building.footprint, building.anchor)
            if (fp.isNotEmpty() && shapeOverlapsFootprint(shape, pos, unit.heading, map, fp)) {
                for (cell in fp) {
                    if (cell in ownerBuildings) {
                        val set = excluded ?: HashSet<Pair<Int, Int>>().also { excluded = it }
                        set.add(cell)
                    }
                }
            }
        }
        return excluded ?: emptySet()
    }

    /**
     * Releases any live building footprint that [unit] ALREADY overlaps at [unit.position] along
     * displacement directions `unit.position -> next` that monotonically separate from that building's
     * footprint rectangle, while keeping underlying hard ground and all other buildings solid.
     */
    fun departingOverlappedBuildingCells(
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        spatialIndex: WorldSpatialIndex?,
        units: Map<String, MutableUnit>,
        unit: MutableUnit,
        next: Position,
        shape: MovementCollisionShape,
        requireExitOrderForSea: Boolean = true,
    ): Set<Pair<Int, Int>> {
        if (next == unit.position) return emptySet()
        val producerCells = departingProducerFootprintCells(
            map = map,
            unit = unit,
            producer = unit.productionOrigin?.let { units[it.producerId] },
            next = next,
            shape = shape,
            requireExitOrderForSea = requireExitOrderForSea,
            buildingTerrain = buildingTerrain,
        )
        val reach = shape.boundingRadius
        if (buildingTerrain == null || reach <= 0.0) {
            return producerCells
        }
        val start = unit.position
        if (!touchesAnyBuildingTile(start, reach, map, buildingTerrain)) return producerCells
        var released: MutableSet<Pair<Int, Int>>? = if (producerCells.isEmpty()) null else producerCells.toMutableSet()
        forEachNearbyLiveBuilding(start, reach, map, buildingTerrain, spatialIndex, units) { other ->
            val building = checkNotNull(other.definition.building)
            val footprintCells = buildingTerrain.footprintCells(map, other.position, building.footprint, building.anchor)
            if (footprintCells.isNotEmpty()) {
                val west = footprintCells.minOf { it.first }.toDouble() * map.tileWidth
                val east = (footprintCells.maxOf { it.first } + 1.0) * map.tileWidth
                val north = footprintCells.minOf { it.second }.toDouble() * map.tileHeight
                val south = (footprintCells.maxOf { it.second } + 1.0) * map.tileHeight
                val overlapsAtStart = CapsuleGeometry.overlapsAxisAlignedRect(shape, start, unit.heading, west, east, north, south)
                if (overlapsAtStart && CapsuleGeometry.separatesFromAxisAlignedRect(shape, start, unit.heading, next, west, east, north, south)) {
                    val acc = released ?: HashSet<Pair<Int, Int>>().also { released = it }
                    acc.addAll(footprintCells)
                }
            }
        }
        return released ?: emptySet()
    }

    /**
     * Static geometric overlap test between [unit]'s authoritative collision hull at its current
     * `(position, heading)` and [producer]'s building footprint (both circles and capsules).
     * Unlike [departingSeaFactoryCells], this does NOT require a non-zero separation vector `next`.
     */
    fun overlapsProducerFootprint(
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        unit: MutableUnit,
        producer: MutableUnit?,
    ): Boolean {
        if (producer?.alive != true) return false
        val building = producer.definition.building ?: return false
        val fp = building.footprint
        val anchor = building.anchor
        val col = if (anchor == null) MapBounds.cell(producer.position.x, map.tileWidth, map.widthTiles)
        else (((producer.position.x.toFloat() - anchor.offsetX) + 1f) * (1f / map.tileWidth.toFloat())).toInt()
        val row = if (anchor == null) MapBounds.cell(producer.position.y, map.tileHeight, map.heightTiles)
        else (((producer.position.y.toFloat() - anchor.offsetY) + 1f) * (1f / map.tileHeight.toFloat())).toInt()
        val minC = (col + fp.left).coerceAtLeast(0)
        val maxC = (col + fp.right).coerceAtMost(map.widthTiles - 1)
        val minR = (row + fp.top).coerceAtLeast(0)
        val maxR = (row + fp.bottom).coerceAtMost(map.heightTiles - 1)
        if (minC > maxC || minR > maxR) return false
        val west = minC.toDouble() * map.tileWidth
        val east = (maxC + 1.0) * map.tileWidth
        val north = minR.toDouble() * map.tileHeight
        val south = (maxR + 1.0) * map.tileHeight
        val r = unit.definition.movementCollision.boundingRadius
        val ux = unit.position.x
        val uy = unit.position.y
        if (ux + r < west || ux - r > east || uy + r < north || uy - r > south) return false
        return CapsuleGeometry.overlapsAxisAlignedRect(
            unit.definition.movementCollision, unit.position, unit.heading, west, east, north, south,
        )
    }

    /**
     * Evaluates and permanently clears one-way factory-exit phasing (`ADR-006` / `ENG-P026-001`)
     * as soon as [unit] dies, is reclaimed/carried/attached, loses its live producer, or its
     * collision hull completely exits its producer building footprint. Never sets the flag back to true.
     */
    fun refreshFactoryExitPhasing(
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        units: Map<String, MutableUnit>,
        unit: MutableUnit,
    ): Boolean {
        if (!unit.factoryExitPhasing) return false
        if (!unit.alive || unit.reclaimed || unit.carriedBy != null || unit.attachment != null) {
            unit.factoryExitPhasing = false
            return false
        }
        val producer = unit.productionOrigin?.let { units[it.producerId] }
        if (producer == null || !producer.alive || producer.reclaimed ||
            !overlapsProducerFootprint(map, buildingTerrain, unit, producer)
        ) {
            unit.factoryExitPhasing = false
            return false
        }
        return true
    }

    /**
     * Returns [producer]'s own footprint cells when [unit] is actively in one-way factory-exit phasing
     * and still physically overlaps [producer]'s footprint (direction-agnostic, while underlying hard
     * terrain and all external buildings remain strictly solid via [leavingGrid]).
     */
    fun phasingProducerFootprintCells(
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        unit: MutableUnit,
        producer: MutableUnit?,
    ): Set<Pair<Int, Int>> {
        if (!unit.factoryExitPhasing || producer?.alive != true || producer.reclaimed) return emptySet()
        if (unit.productionOrigin?.producerId != producer.unitId) return emptySet()
        val building = producer.definition.building ?: return emptySet()
        if (!overlapsProducerFootprint(map, buildingTerrain, unit, producer)) return emptySet()
        return buildingTerrain?.footprintCells(map, producer.position, building.footprint, building.anchor)
            ?: pureFootprintCells(map, producer.position, building.footprint, building.anchor)
    }

    /**
     * Releases ONLY [producer]'s own physical building footprint cells when [unit] was produced by
     * [producer], still overlaps its footprint, and is moving/being pushed outward toward the south
     * exit (or monotonically separating from the footprint). Works for sea, land, mech, experimental,
     * and base factories alike while keeping underlying hard terrain and all other buildings solid.
     */
    fun departingProducerFootprintCells(
        map: MapDefinition,
        unit: MutableUnit,
        producer: MutableUnit?,
        next: Position,
        shape: MovementCollisionShape,
        requireExitOrderForSea: Boolean = false,
        buildingTerrain: DynamicBuildingGrid? = null,
    ): Set<Pair<Int, Int>> {
        if (producer?.alive != true || next == unit.position) return emptySet()
        val building = producer.definition.building ?: return emptySet()
        val prod = producer.definition.production ?: return emptySet()
        if (unit.factoryExitPhasing && unit.productionOrigin?.producerId == producer.unitId) {
            val phasingCells = phasingProducerFootprintCells(map, buildingTerrain, unit, producer)
            if (phasingCells.isNotEmpty()) return phasingCells
        }
        if (prod.exitProfile == FactoryExitProfile.NATIVE_SEA) {
            return departingSeaFactoryCells(
                map = map,
                unit = unit,
                producer = producer,
                next = next,
                shape = shape,
                requireExitOrder = requireExitOrderForSea,
                buildingTerrain = buildingTerrain,
            )
        }
        if (unit.productionOrigin?.producerId != producer.unitId) return emptySet()
        val start = unit.position
        val fp = building.footprint
        val anchor = building.anchor
        val col = if (anchor == null) MapBounds.cell(producer.position.x, map.tileWidth, map.widthTiles)
        else (((producer.position.x.toFloat() - anchor.offsetX) + 1f) * (1f / map.tileWidth.toFloat())).toInt()
        val row = if (anchor == null) MapBounds.cell(producer.position.y, map.tileHeight, map.heightTiles)
        else (((producer.position.y.toFloat() - anchor.offsetY) + 1f) * (1f / map.tileHeight.toFloat())).toInt()
        val minC = (col + fp.left).coerceAtLeast(0)
        val maxC = (col + fp.right).coerceAtMost(map.widthTiles - 1)
        val minR = (row + fp.top).coerceAtLeast(0)
        val maxR = (row + fp.bottom).coerceAtMost(map.heightTiles - 1)
        if (minC > maxC || minR > maxR) return emptySet()
        val west = minC.toDouble() * map.tileWidth
        val east = (maxC + 1.0) * map.tileWidth
        val north = minR.toDouble() * map.tileHeight
        val south = (maxR + 1.0) * map.tileHeight
        val boundR = shape.boundingRadius
        if (start.x + boundR < west || start.x - boundR > east || start.y + boundR < north || start.y - boundR > south) {
            return emptySet()
        }
        if (!CapsuleGeometry.overlapsAxisAlignedRect(shape, start, unit.heading, west, east, north, south)) {
            return emptySet()
        }
        val notDriftingInward = (start.x in west..east) ||
            (start.x < west && next.x <= start.x) ||
            (start.x > east && next.x >= start.x)
        val headingSouthOut = next.y > start.y && start.y >= producer.position.y - 10.0 && notDriftingInward
        val separating = headingSouthOut ||
            CapsuleGeometry.separatesFromAxisAlignedRect(shape, start, unit.heading, next, west, east, north, south)
        if (!separating) return emptySet()
        return buildingTerrain?.footprintCells(map, producer.position, building.footprint, building.anchor)
            ?: pureFootprintCells(map, producer.position, building.footprint, building.anchor)
    }

    fun departingSeaFactoryCells(
        map: MapDefinition,
        unit: MutableUnit,
        producer: MutableUnit?,
        next: Position,
        shape: MovementCollisionShape,
        requireExitOrder: Boolean = true,
        buildingTerrain: DynamicBuildingGrid? = null,
    ): Set<Pair<Int, Int>> {
        if (producer?.alive != true || producer.definition.production?.exitProfile != FactoryExitProfile.NATIVE_SEA ||
            (requireExitOrder && unit.originMoveId == null) || next == unit.position
        ) return emptySet()
        val start = unit.position
        if (shape is MovementCollisionShape.Rectangle &&
            (start.y < producer.position.y || next.y <= start.y)
        ) return emptySet()
        val building = checkNotNull(producer.definition.building)
        val fp = building.footprint
        val anchor = building.anchor
        val col = if (anchor == null) MapBounds.cell(producer.position.x, map.tileWidth, map.widthTiles)
        else (((producer.position.x.toFloat() - anchor.offsetX) + 1f) * (1f / map.tileWidth.toFloat())).toInt()
        val row = if (anchor == null) MapBounds.cell(producer.position.y, map.tileHeight, map.heightTiles)
        else (((producer.position.y.toFloat() - anchor.offsetY) + 1f) * (1f / map.tileHeight.toFloat())).toInt()
        val minC = (col + fp.left).coerceAtLeast(0)
        val maxC = (col + fp.right).coerceAtMost(map.widthTiles - 1)
        val minR = (row + fp.top).coerceAtLeast(0)
        val maxR = (row + fp.bottom).coerceAtMost(map.heightTiles - 1)
        if (minC > maxC || minR > maxR) return emptySet()
        val west = minC.toDouble() * map.tileWidth
        val east = (maxC + 1.0) * map.tileWidth
        val north = minR.toDouble() * map.tileHeight
        val south = (maxR + 1.0) * map.tileHeight
        val boundR = shape.boundingRadius
        if (start.x + boundR < west || start.x - boundR > east || start.y + boundR < north || start.y - boundR > south) {
            return emptySet()
        }
        val leaving = when (shape) {
            is MovementCollisionShape.Circle ->
                CircularTerrain.separatesFrom(start, next.x - start.x, next.y - start.y, shape.radius, west, east, north, south)
            is MovementCollisionShape.Rectangle ->
                start.y - boundR < south &&
                    CapsuleGeometry.overlapsAxisAlignedRect(shape, start, unit.heading, west, east, north, south) &&
                    (requireExitOrder || CapsuleGeometry.separatesFromAxisAlignedRect(shape, start, unit.heading, next, west, east, north, south))
        }
        if (!leaving) return emptySet()
        return buildingTerrain?.footprintCells(map, producer.position, building.footprint, building.anchor)
            ?: pureFootprintCells(map, producer.position, building.footprint, building.anchor)
    }

    private fun pureFootprintCells(
        map: MapDefinition,
        position: Position,
        shape: com.rustedwarfare.reforge.core.content.BuildingFootprint,
        anchor: com.rustedwarfare.reforge.core.content.FootprintAnchor?,
    ): Set<Pair<Int, Int>> {
        val column = if (anchor == null) MapBounds.cell(position.x, map.tileWidth, map.widthTiles)
        else (((position.x.toFloat() - anchor.offsetX) + 1f) * (1f / map.tileWidth.toFloat())).toInt()
        val row = if (anchor == null) MapBounds.cell(position.y, map.tileHeight, map.heightTiles)
        else (((position.y.toFloat() - anchor.offsetY) + 1f) * (1f / map.tileHeight.toFloat())).toInt()
        val cells = LinkedHashSet<Pair<Int, Int>>()
        for (r in (row + shape.top)..(row + shape.bottom)) {
            for (c in (column + shape.left)..(column + shape.right)) {
                if (c in 0 until map.widthTiles && r in 0 until map.heightTiles) cells.add(c to r)
            }
        }
        return cells
    }

    fun leavingGrid(
        collisionMap: MapDefinition,
        hardGroundMap: MapDefinition,
        movementType: MovementType,
        escapedCells: Set<Pair<Int, Int>>,
        ordinaryGrid: HullTerrainGrid?,
    ): HullTerrainGrid? {
        if (escapedCells.isEmpty()) return ordinaryGrid
        return HullTerrainGrid.leavingProducer(collisionMap, hardGroundMap, movementType, escapedCells)
    }

    /**
     * Resolves circular terrain translation & wall-sliding while preventing internal 20x20 sub-tile
     * seam snags when sliding tangentially along an already-overlapped multi-tile building footprint.
     */
    fun resolveCircleTranslation(
        circle: CircularTerrain,
        collisionMap: MapDefinition,
        hardGroundMap: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        spatialIndex: WorldSpatialIndex?,
        units: Map<String, MutableUnit>,
        unit: MutableUnit,
        movementType: MovementType,
        ordinaryGrid: HullTerrainGrid,
        candidate: Position,
        shape: MovementCollisionShape.Circle,
        producerCells: Set<Pair<Int, Int>>,
    ): Position {
        val start = unit.position
        if (producerCells.isNotEmpty()) {
            val grid = checkNotNull(leavingGrid(collisionMap, hardGroundMap, movementType, producerCells, ordinaryGrid))
            return circle.resolve(grid, start, candidate)
        }
        val direct = circle.resolveWithSlide(ordinaryGrid, start, candidate)
        if (direct != start || buildingTerrain == null || candidate == start) return direct

        var best = start
        var bestDistSq = 0.0
        val axes = arrayOf(Position(candidate.x, start.y), Position(start.x, candidate.y))
        for (axisCandidate in axes) {
            if (axisCandidate == start) continue
            val axisCells = departingOverlappedBuildingCells(
                hardGroundMap, buildingTerrain, spatialIndex, units, unit, axisCandidate, shape,
            )
            if (axisCells.isEmpty()) continue
            val axisGrid = checkNotNull(leavingGrid(collisionMap, hardGroundMap, movementType, axisCells, ordinaryGrid))
            val resolved = circle.resolve(axisGrid, start, axisCandidate)
            val dSq = ScreenPlane.distanceSquared(start, resolved)
            if (dSq > bestDistSq) {
                bestDistSq = dSq
                best = resolved
            }
        }
        return best
    }

    private fun touchesAnyBuildingTile(
        pos: Position,
        radius: Double,
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid,
    ): Boolean {
        val c0 = floor((pos.x - radius) / map.tileWidth).toInt().coerceAtLeast(0)
        val c1 = floor((pos.x + radius) / map.tileWidth).toInt().coerceAtMost(map.widthTiles - 1)
        val r0 = floor((pos.y - radius) / map.tileHeight).toInt().coerceAtLeast(0)
        val r1 = floor((pos.y + radius) / map.tileHeight).toInt().coerceAtMost(map.heightTiles - 1)
        for (r in r0..r1) {
            val minY = r.toDouble() * map.tileHeight
            val maxY = minY + map.tileHeight
            for (c in c0..c1) {
                if (!buildingTerrain.isBuildingCell(c, r)) continue
                val minX = c.toDouble() * map.tileWidth
                val maxX = minX + map.tileWidth
                val ox = pos.x - pos.x.coerceIn(minX, maxX)
                val oy = pos.y - pos.y.coerceIn(minY, maxY)
                if (ox * ox + oy * oy < radius * radius) return true
            }
        }
        return false
    }

    private fun shapeOverlapsFootprint(
        shape: MovementCollisionShape,
        pos: Position,
        heading: Double,
        map: MapDefinition,
        fp: Set<Pair<Int, Int>>,
    ): Boolean {
        val west = fp.minOf { it.first }.toDouble() * map.tileWidth
        val east = (fp.maxOf { it.first } + 1.0) * map.tileWidth
        val north = fp.minOf { it.second }.toDouble() * map.tileHeight
        val south = (fp.maxOf { it.second } + 1.0) * map.tileHeight
        return CapsuleGeometry.overlapsAxisAlignedRect(shape, pos, heading, west, east, north, south)
    }

    private inline fun forEachNearbyLiveBuilding(
        pos: Position,
        radius: Double,
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid,
        spatialIndex: WorldSpatialIndex?,
        units: Map<String, MutableUnit>,
        visit: (MutableUnit) -> Unit,
    ) {
        val reach = radius + maxOf(map.tileWidth, map.tileHeight) * buildingTerrain.maxHalfExtentTiles.toDouble()
        if (spatialIndex != null && !spatialIndex.isEmpty()) {
            val candidates = spatialIndex.queryAllLayersCenterBox(pos, reach)
            for (i in 0 until candidates.size) {
                val other = candidates[i]
                if (other.alive && other.definition.building != null) visit(other)
            }
        } else {
            for (other in units.values) {
                if (other.alive && other.definition.building != null) visit(other)
            }
        }
    }
}

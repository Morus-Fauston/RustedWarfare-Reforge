package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit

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

        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val scale = maxOf(map.widthTiles * tw, map.heightTiles * th, reach)
        var excluded: HashSet<Pair<Int, Int>>? = null
        forEachNearbyLiveBuilding(pos, reach, map, buildingTerrain, spatialIndex, units) { buildingUnit ->
            val building = checkNotNull(buildingUnit.definition.building)
            val fp = buildingTerrain.footprintCells(map, buildingUnit.position, building.footprint, building.anchor)
            if (fp.isNotEmpty() && shapeOverlapsFootprint(shape, pos, unit.heading, map, fp)) {
                for (cell in fp) {
                    if (cell in ownerBuildings) {
                        val cellLeft = cell.first * tw
                        val cellTop = cell.second * th
                        if (CapsuleGeometry.overlapsAxisAlignedRect(
                                shape, pos, unit.heading, cellLeft, cellLeft + tw, cellTop, cellTop + th, scale,
                            )
                        ) {
                            val set = excluded ?: HashSet<Pair<Int, Int>>().also { excluded = it }
                            set.add(cell)
                        }
                    }
                }
            }
        }
        return excluded ?: emptySet()
    }

    internal data class RectangleTranslationResolution(
        val position: Position,
        val escapedCells: Set<Pair<Int, Int>>,
        val grid: HullTerrainGrid,
    )

    /**
     * Computes the exact set of passable-on-[map] building cells $S_{\text{overlap}}$ currently
     * overlapped by [unit] at its present `(position, heading)`:
     * - While [unit] is in `factoryExitPhasing` and its center still lies inside its own live
     *   parent factory footprint, includes that parent factory's passable footprint cells so units
     *   born in inner tiles can traverse to the doorway;
     * - For every non-parent live building (and for the parent factory once [unit]'s center has
     *   exited its footprint), includes ONLY the specific cells `(c, r)` already physically
     *   overlapped by [unit]'s hull, guaranteeing $S_{\text{overlap}}(t+1) \subseteq S_{\text{overlap}}(t)$.
     */
    fun overlappedBuildingCells(
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        spatialIndex: WorldSpatialIndex?,
        units: Map<String, MutableUnit>,
        unit: MutableUnit,
        shapeOverride: MovementCollisionShape? = null,
        headingOverride: Double = unit.heading,
        liveBuildingsOverride: List<MutableUnit>? = null,
    ): Set<Pair<Int, Int>> {
        if (!unit.alive || unit.reclaimed || unit.carriedBy != null || unit.attachment != null) return emptySet()
        val mvType = UnitLocomotion.movement(unit).type
        if (mvType == MovementType.AIR || mvType == MovementType.NONE) return emptySet()
        val shape = shapeOverride ?: unit.definition.movementCollision
        val reach = shape.boundingRadius
        if (reach <= 0.0) return emptySet()
        val pos = unit.position
        if (buildingTerrain != null && !touchesAnyBuildingTile(pos, reach, map, buildingTerrain)) {
            val prod = unit.productionOrigin?.let { units[it.producerId] }
            if (!unit.factoryExitPhasing || !overlapsProducerFootprint(map, buildingTerrain, unit, prod)) {
                return emptySet()
            }
        }
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val scale = maxOf(map.widthTiles * tw, map.heightTiles * th, reach)
        val hardGround = map.blockingFor(mvType)
        val ownProducerId = unit.productionOrigin?.producerId
        var overlapped: LinkedHashSet<Pair<Int, Int>>? = null

        fun inspectBuilding(other: MutableUnit) {
            if (!other.alive || other.reclaimed) return
            val bld = other.definition.building ?: return
            val bounds = buildingFootprintBounds(map, other.position, bld.footprint, bld.anchor) ?: return
            val west = bounds.minC * tw
            val east = (bounds.maxC + 1) * tw
            val north = bounds.minR * th
            val south = (bounds.maxR + 1) * th
            if (pos.x + reach < west || pos.x - reach > east || pos.y + reach < north || pos.y - reach > south) return
            if (!CapsuleGeometry.overlapsAxisAlignedRect(shape, pos, headingOverride, west, east, north, south, scale)) return
            val centerInsideOwnProducer = unit.factoryExitPhasing &&
                unit.phasingCenterInBuilding &&
                ownProducerId != null &&
                other.unitId == ownProducerId &&
                pos.x in west..east &&
                pos.y in north..south
            for (r in bounds.minR..bounds.maxR) {
                val cellTop = r * th
                val cellBottom = cellTop + th
                for (c in bounds.minC..bounds.maxC) {
                    if (hardGround.isBlocked(c, r)) continue
                    val cellLeft = c * tw
                    val cellRight = cellLeft + tw
                    if (centerInsideOwnProducer ||
                        CapsuleGeometry.overlapsAxisAlignedRect(
                            shape, pos, headingOverride, cellLeft, cellRight, cellTop, cellBottom, scale,
                        )
                    ) {
                        val acc = overlapped ?: LinkedHashSet<Pair<Int, Int>>(8).also { overlapped = it }
                        acc.add(c to r)
                    }
                }
            }
        }

        if (liveBuildingsOverride != null) {
            for (i in 0 until liveBuildingsOverride.size) inspectBuilding(liveBuildingsOverride[i])
        } else if (buildingTerrain != null) {
            forEachNearbyLiveBuilding(pos, reach, map, buildingTerrain, spatialIndex, units, ::inspectBuilding)
        } else {
            val prod = ownProducerId?.let { units[it] }
            if (prod != null) inspectBuilding(prod)
        }
        return overlapped ?: emptySet()
    }

    private data class TileBounds(val minC: Int, val maxC: Int, val minR: Int, val maxR: Int)

    private fun buildingFootprintBounds(
        map: MapDefinition,
        position: Position,
        fp: com.rustedwarfare.reforge.core.content.BuildingFootprint,
        anchor: com.rustedwarfare.reforge.core.content.FootprintAnchor?,
    ): TileBounds? {
        val col = if (anchor == null) MapBounds.cell(position.x, map.tileWidth, map.widthTiles)
        else (((position.x.toFloat() - anchor.offsetX) + 1f) * (1f / map.tileWidth.toFloat())).toInt()
        val row = if (anchor == null) MapBounds.cell(position.y, map.tileHeight, map.heightTiles)
        else (((position.y.toFloat() - anchor.offsetY) + 1f) * (1f / map.tileHeight.toFloat())).toInt()
        val minC = (col + fp.left).coerceAtLeast(0)
        val maxC = (col + fp.right).coerceAtMost(map.widthTiles - 1)
        val minR = (row + fp.top).coerceAtLeast(0)
        val maxR = (row + fp.bottom).coerceAtMost(map.heightTiles - 1)
        return if (minC <= maxC && minR <= maxR) TileBounds(minC, maxC, minR, maxR) else null
    }

    private fun isCenterInsideAnyLiveBuilding(
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        spatialIndex: WorldSpatialIndex?,
        units: Map<String, MutableUnit>,
        unit: MutableUnit,
        mvType: MovementType,
    ): Boolean {
        val pos = unit.position
        val col = MapBounds.cell(pos.x, map.tileWidth, map.widthTiles)
        val row = MapBounds.cell(pos.y, map.tileHeight, map.heightTiles)
        if (col !in 0 until map.widthTiles || row !in 0 until map.heightTiles) return false
        if (map.blockingFor(mvType).isBlocked(col, row)) return false
        if (buildingTerrain != null && !buildingTerrain.isBuildingCell(col, row)) return false
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        var inside = false
        if (buildingTerrain != null) {
            forEachNearbyLiveBuilding(pos, maxOf(tw, th), map, buildingTerrain, spatialIndex, units) { other ->
                if (!inside && other.alive && !other.reclaimed) {
                    val bld = other.definition.building
                    if (bld != null) {
                        val b = buildingFootprintBounds(map, other.position, bld.footprint, bld.anchor)
                        if (b != null && pos.x >= b.minC * tw && pos.x <= (b.maxC + 1) * tw &&
                            pos.y >= b.minR * th && pos.y <= (b.maxR + 1) * th
                        ) {
                            inside = true
                        }
                    }
                }
            }
        } else {
            val prod = unit.productionOrigin?.let { units[it.producerId] }
            if (prod?.alive == true && !prod.reclaimed) {
                val bld = prod.definition.building
                if (bld != null) {
                    val b = buildingFootprintBounds(map, prod.position, bld.footprint, bld.anchor)
                    if (b != null && pos.x >= b.minC * tw && pos.x <= (b.maxC + 1) * tw &&
                        pos.y >= b.minR * th && pos.y <= (b.maxR + 1) * th
                    ) {
                        inside = true
                    }
                }
            }
        }
        return inside
    }

    /**
     * Releases ONLY already-overlapped building cells along displacement directions
     * `unit.position -> next` that monotonically separate from each overlapped building's
     * footprint rectangle, while keeping underlying hard ground and all unoverlapped cells solid.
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
        liveBuildingsOverride: List<MutableUnit>? = null,
    ): Set<Pair<Int, Int>> {
        if (next == unit.position) return emptySet()
        val producer = unit.productionOrigin?.let { units[it.producerId] }
        val producerCells = departingProducerFootprintCells(
            map = map,
            unit = unit,
            producer = producer,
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
        val mvType = UnitLocomotion.movement(unit).type
        val hardGround = map.blockingFor(mvType)
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val scale = maxOf(map.widthTiles * tw, map.heightTiles * th, reach)
        var released: MutableSet<Pair<Int, Int>>? = if (producerCells.isEmpty()) null else LinkedHashSet(producerCells)
        fun inspectDepartingBuilding(other: MutableUnit) {
            if (!other.alive || other.reclaimed || (other.unitId == producer?.unitId && producerCells.isNotEmpty())) return
            val building = other.definition.building ?: return
            val bounds = buildingFootprintBounds(map, other.position, building.footprint, building.anchor) ?: return
            val west = bounds.minC * tw
            val east = (bounds.maxC + 1) * tw
            val north = bounds.minR * th
            val south = (bounds.maxR + 1) * th
            if (start.x + reach < west || start.x - reach > east || start.y + reach < north || start.y - reach > south) {
                return
            }
            val overlapsAtStart = CapsuleGeometry.overlapsAxisAlignedRect(
                shape, start, unit.heading, west, east, north, south, scale,
            )
            if (overlapsAtStart &&
                CapsuleGeometry.separatesFromAxisAlignedRect(shape, start, unit.heading, next, west, east, north, south)
            ) {
                for (r in bounds.minR..bounds.maxR) {
                    val cellTop = r * th
                    val cellBottom = cellTop + th
                    for (c in bounds.minC..bounds.maxC) {
                        if (hardGround.isBlocked(c, r)) continue
                        val cellLeft = c * tw
                        val cellRight = cellLeft + tw
                        if (CapsuleGeometry.overlapsAxisAlignedRect(
                                shape, start, unit.heading, cellLeft, cellRight, cellTop, cellBottom, scale,
                            )
                        ) {
                            val acc = released ?: LinkedHashSet<Pair<Int, Int>>(8).also { released = it }
                            acc.add(c to r)
                        }
                    }
                }
            }
        }
        if (liveBuildingsOverride != null) {
            for (i in 0 until liveBuildingsOverride.size) inspectDepartingBuilding(liveBuildingsOverride[i])
        } else {
            forEachNearbyLiveBuilding(start, reach, map, buildingTerrain, spatialIndex, units, ::inspectDepartingBuilding)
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
     * Evaluates and permanently clears one-way factory-exit phasing (`ADR-006` / `ENG-P026-001` /
     * `ENG-P029-002`) only when [unit] dies, is reclaimed/carried/attached, or its collision hull
     * completely clears all currently overlapped live building cells ($S_{\text{overlap}} = \varnothing$)
     * and fits on authoritative terrain (`poseFits == true`). Never sets the flag back to true.
     */
    fun refreshFactoryExitPhasing(
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        units: Map<String, MutableUnit>,
        unit: MutableUnit,
        spatialIndex: WorldSpatialIndex? = null,
    ): Boolean {
        if (!unit.factoryExitPhasing) {
            unit.phasingCenterInBuilding = false
            return false
        }
        if (!unit.alive || unit.reclaimed || unit.carriedBy != null || unit.attachment != null ||
            unit.definition.building != null
        ) {
            unit.factoryExitPhasing = false
            return false
        }
        val mvType = UnitLocomotion.movement(unit).type
        if (mvType == MovementType.AIR || mvType == MovementType.NONE) {
            unit.factoryExitPhasing = false
            return false
        }
        val overlapped = overlappedBuildingCells(map, buildingTerrain, spatialIndex, units, unit)
        if (overlapped.isEmpty()) {
            val shape = UnitLocomotion.terrainHull(unit, map)
            val baseFits = shape == null ||
                UnitContact.poseFits(shape, unit.position, unit.heading, HullTerrainGrid.authoritative(map, mvType))
            if (baseFits) {
                if (unit.phasingFriendlyClearanceTicks < MAX_FRIENDLY_EXIT_PHASING_TICKS &&
                    shouldRetainFriendlyOverlapPhasing(unit, units, spatialIndex)
                ) {
                    unit.phasingCenterInBuilding = false
                    unit.phasingFriendlyClearance = true
                    unit.phasingFriendlyClearanceTicks = unit.phasingFriendlyClearanceTicks + 1
                    return true
                }
                unit.factoryExitPhasing = false
                return false
            }
        }
        unit.phasingFriendlyClearance = false
        if (unit.phasingCenterInBuilding &&
            !isCenterInsideAnyLiveBuilding(map, buildingTerrain, spatialIndex, units, unit, mvType)
        ) {
            unit.phasingCenterInBuilding = false
        }
        return true
    }

    private const val MAX_FRIENDLY_EXIT_PHASING_RADIUS: Double = 480.0
    internal const val MAX_FRIENDLY_EXIT_PHASING_TICKS: Int = 180

    /**
     * Keeps one-way phasing active ONLY against already-overlapped same-team friendly rigid cores
     * after clearing the parent building footprint so a departing unit moving toward its outer
     * staging slot cannot weld into a concentric rigid-core stack right outside the doorway.
     * Enemies, static terrain, buildings, and settled/out-of-range units are strictly never exempted.
     */
    private fun shouldRetainFriendlyOverlapPhasing(
        unit: MutableUnit,
        units: Map<String, MutableUnit>,
        spatialIndex: WorldSpatialIndex?,
    ): Boolean {
        if (UnitLocomotion.movement(unit).type == MovementType.WATER) return false
        if (unit.landingMember?.group?.noParkingCorridor == null) return false
        if (unit.originMoveId?.startsWith("production-exit:") != true) return false
        val target = unit.moveTarget ?: return false
        if (ScreenPlane.distanceSquared(unit.position, target) <= 16.0) return false
        val producerId = unit.productionOrigin?.producerId ?: return false
        val producer = units[producerId] ?: return false
        if (!producer.alive || producer.reclaimed) return false
        if (ScreenPlane.distanceSquared(unit.position, producer.position) >
            MAX_FRIENDLY_EXIT_PHASING_RADIUS * MAX_FRIENDLY_EXIT_PHASING_RADIUS
        ) {
            return false
        }
        val uLayer = UnitContact.layer(unit) ?: return false
        val ownBr = unit.definition.movementCollision.boundingRadius
        val scanR = ownBr + 48.0
        val forceStrict = spatialIndex?.forceStrictHardHull ?: false
        fun overlapsFriendlyCore(other: MutableUnit): Boolean {
            if (other === unit || !other.alive || other.reclaimed) return false
            if (other.carriedBy != null || other.attachment != null || other.definition.building != null) return false
            if (UnitContact.layer(other) != uLayer) return false
            val sameSide = unit.ownerPlayerId == other.ownerPlayerId ||
                (unit.ownerTeamId != null && unit.ownerTeamId == other.ownerTeamId)
            if (!sameSide) return false
            val coreA = unit.definition.pairHardCoreShape(other.definition, forceStrict)
            val coreB = other.definition.pairHardCoreShape(unit.definition, forceStrict)
            return UnitContact.posesOverlap(coreA, unit.position, unit.heading, coreB, other.position, other.heading)
        }
        if (spatialIndex != null && !spatialIndex.isEmpty()) {
            var hit = false
            spatialIndex.forEachInBoundsUnordered(
                SpatialLayer.fromContact(uLayer),
                unit.position.x - scanR, unit.position.x + scanR,
                unit.position.y - scanR, unit.position.y + scanR,
            ) { other ->
                if (overlapsFriendlyCore(other)) {
                    hit = true
                    true
                } else false
            }
            return hit
        }
        for (other in units.values) {
            if (overlapsFriendlyCore(other)) return true
        }
        return false
    }

    /**
     * Returns all currently overlapped live building cells $S_{\text{overlap}}$ while [unit] is
     * actively in one-way factory-exit phasing (falling back to single-[producer] check when
     * `units` is unavailable).
     */
    fun phasingProducerFootprintCells(
        map: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        unit: MutableUnit,
        producer: MutableUnit?,
        spatialIndex: WorldSpatialIndex? = null,
        units: Map<String, MutableUnit>? = null,
    ): Set<Pair<Int, Int>> {
        if (!unit.factoryExitPhasing) return emptySet()
        if (units != null) {
            return overlappedBuildingCells(map, buildingTerrain, spatialIndex, units, unit)
        }
        if (producer?.alive != true || producer.reclaimed) return emptySet()
        if (unit.productionOrigin?.producerId != producer.unitId) return emptySet()
        val building = producer.definition.building ?: return emptySet()
        if (!overlapsProducerFootprint(map, buildingTerrain, unit, producer)) return emptySet()
        return buildingTerrain?.footprintCells(map, producer.position, building.footprint, building.anchor)
            ?: pureFootprintCells(map, producer.position, building.footprint, building.anchor)
    }

    /**
     * Releases ONLY [producer]'s own physical building cells that [unit] overlaps when moving or
     * being pushed outward (while [unit]'s center is still inside [producer] during active phasing,
     * allows interior maneuvering across [producer]'s passable cells; once center exits [producer],
     * strictly restricts to currently overlapped cells along monotonically separating vectors).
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
        if (producer?.alive != true || producer.reclaimed || next == unit.position) return emptySet()
        val building = producer.definition.building ?: return emptySet()
        val prod = producer.definition.production ?: return emptySet()
        if (prod.exitProfile == FactoryExitProfile.NATIVE_SEA && !unit.factoryExitPhasing) {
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
        val bounds = buildingFootprintBounds(map, producer.position, building.footprint, building.anchor)
            ?: return emptySet()
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val west = bounds.minC * tw
        val east = (bounds.maxC + 1) * tw
        val north = bounds.minR * th
        val south = (bounds.maxR + 1) * th
        val boundR = shape.boundingRadius
        if (start.x + boundR < west || start.x - boundR > east || start.y + boundR < north || start.y - boundR > south) {
            return emptySet()
        }
        val scale = maxOf(map.widthTiles * tw, map.heightTiles * th, boundR)
        if (!CapsuleGeometry.overlapsAxisAlignedRect(shape, start, unit.heading, west, east, north, south, scale)) {
            return emptySet()
        }
        val mvType = UnitLocomotion.movement(unit).type
        val hardGround = map.blockingFor(mvType)
        val centerInsideProducer = start.x in west..east && start.y in north..south
        if (unit.factoryExitPhasing && unit.phasingCenterInBuilding && centerInsideProducer) {
            val allPassable = LinkedHashSet<Pair<Int, Int>>(9)
            for (r in bounds.minR..bounds.maxR) {
                for (c in bounds.minC..bounds.maxC) {
                    if (!hardGround.isBlocked(c, r)) allPassable.add(c to r)
                }
            }
            return allPassable
        }
        if (prod.exitProfile == FactoryExitProfile.NATIVE_SEA && !unit.factoryExitPhasing) {
            return emptySet()
        }
        val notDriftingInward = (start.x in west..east) ||
            (start.x < west && next.x <= start.x) ||
            (start.x > east && next.x >= start.x)
        val headingSouthOut = next.y > start.y && start.y >= producer.position.y - 10.0 && notDriftingInward
        val separating = (unit.factoryExitPhasing && prod.exitProfile == FactoryExitProfile.NATIVE_SEA) ||
            headingSouthOut ||
            CapsuleGeometry.separatesFromAxisAlignedRect(shape, start, unit.heading, next, west, east, north, south)
        if (!separating) return emptySet()
        if (!unit.factoryExitPhasing && centerInsideProducer) {
            return buildingTerrain?.footprintCells(map, producer.position, building.footprint, building.anchor)
                ?: pureFootprintCells(map, producer.position, building.footprint, building.anchor)
        }
        val overlappedTiles = LinkedHashSet<Pair<Int, Int>>(6)
        for (r in bounds.minR..bounds.maxR) {
            val cellTop = r * th
            val cellBottom = cellTop + th
            for (c in bounds.minC..bounds.maxC) {
                if (hardGround.isBlocked(c, r)) continue
                val cellLeft = c * tw
                val cellRight = cellLeft + tw
                if (CapsuleGeometry.overlapsAxisAlignedRect(
                        shape, start, unit.heading, cellLeft, cellRight, cellTop, cellBottom, scale,
                    )
                ) {
                    overlappedTiles.add(c to r)
                }
            }
        }
        return overlappedTiles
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
            val resolved = circle.resolve(grid, start, candidate)
            return if (resolved == start ||
                !UnitContact.poseFits(shape, start, unit.heading, grid) ||
                UnitContact.poseFits(shape, resolved, unit.heading, grid)
            ) {
                resolved
            } else {
                UnitContact.lastLegalPoint(start, resolved) {
                    UnitContact.poseFits(shape, it, unit.heading, grid)
                }
            }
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
            var resolved = circle.resolve(axisGrid, start, axisCandidate)
            if (resolved != start &&
                UnitContact.poseFits(shape, start, unit.heading, axisGrid) &&
                !UnitContact.poseFits(shape, resolved, unit.heading, axisGrid)
            ) {
                resolved = UnitContact.lastLegalPoint(start, resolved) {
                    UnitContact.poseFits(shape, it, unit.heading, axisGrid)
                }
            }
            val dSq = ScreenPlane.distanceSquared(start, resolved)
            if (dSq > bestDistSq) {
                bestDistSq = dSq
                best = resolved
            }
        }
        return best
    }

    /**
     * Resolves capsule terrain translation with orthogonal axis-projection escape fallback when
     * [unit] already overlaps a building footprint and a diagonal step `start -> candidate` is
     * rejected by an adjacent building edge (`ENG-P029-002` `Q1-C`).
     */
    @Suppress("LongParameterList")
    fun resolveRectangleTranslation(
        rectangle: RectangularTerrain,
        useFluidCapsuleSlide: Boolean,
        collisionMap: MapDefinition,
        hardGroundMap: MapDefinition,
        buildingTerrain: DynamicBuildingGrid?,
        spatialIndex: WorldSpatialIndex?,
        units: Map<String, MutableUnit>,
        unit: MutableUnit,
        movementType: MovementType,
        authoritativeGrid: HullTerrainGrid,
        directTranslationGrid: HullTerrainGrid,
        candidate: Position,
        shape: MovementCollisionShape.Rectangle,
        directEscapedCells: Set<Pair<Int, Int>>,
    ): RectangleTranslationResolution {
        val start = unit.position
        val direct = if (useFluidCapsuleSlide) {
            rectangle.resolveWithSlide(directTranslationGrid, start, candidate)
        } else {
            rectangle.resolve(directTranslationGrid, start, candidate)
        }
        if (direct != start || buildingTerrain == null || candidate == start) {
            return RectangleTranslationResolution(direct, directEscapedCells, directTranslationGrid)
        }
        if (!unit.factoryExitPhasing && !touchesAnyBuildingTile(start, shape.boundingRadius, hardGroundMap, buildingTerrain)) {
            return RectangleTranslationResolution(direct, directEscapedCells, directTranslationGrid)
        }

        var bestPos = start
        var bestDistSq = 0.0
        var bestCells = directEscapedCells
        var bestGrid = directTranslationGrid
        val axes = arrayOf(Position(start.x, candidate.y), Position(candidate.x, start.y))
        for (axisCandidate in axes) {
            if (axisCandidate == start) continue
            val axisCells = departingOverlappedBuildingCells(
                hardGroundMap, buildingTerrain, spatialIndex, units, unit, axisCandidate, shape,
            )
            if (axisCells.isEmpty()) continue
            val axisGrid = checkNotNull(leavingGrid(collisionMap, hardGroundMap, movementType, axisCells, authoritativeGrid))
            val resolved = rectangle.resolve(axisGrid, start, axisCandidate)
            val dSq = ScreenPlane.distanceSquared(start, resolved)
            if (dSq > bestDistSq && UnitContact.poseFits(shape, resolved, unit.heading, axisGrid)) {
                bestDistSq = dSq
                bestPos = resolved
                bestCells = axisCells
                bestGrid = axisGrid
            }
        }
        return RectangleTranslationResolution(bestPos, bestCells, bestGrid)
    }

    internal fun touchesAnyBuildingTile(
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
            spatialIndex.forEachInAllLayersCenterBoxUnordered(pos, reach) { other ->
                if (other.alive && other.definition.building != null) visit(other)
            }
        } else {
            for (other in units.values) {
                if (other.alive && other.definition.building != null) visit(other)
            }
        }
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.*
import kotlin.math.cos
import kotlin.math.sin

internal data class FactoryBirth(val position: Position, val heading: Double, val target: Position,
    val protection: Float, val fallback: Boolean = false)

/** Capability-driven factory exit geometry and admissibility (zero unit ID whitelists). */
internal object FactoryExit {
    fun isNativeSeaDeparture(unit: MutableUnit): Boolean =
        unit.productionOrigin?.let { origin ->
            origin.exitProfile == FactoryExitProfile.NATIVE_SEA ||
                (origin.exitProfile == null && unit.definition.movement.type == MovementType.WATER)
        } == true && unit.originMoveId == "production-exit:${unit.unitId}"

    fun waitingNativeSeaDepartures(map: MapDefinition, units: Map<String, MutableUnit>): Set<String> {
        val waiting = hashSetOf<String>()
        val byFactory = units.values.filter {
            it.alive && it.carriedBy == null && it.moveTarget != null && isNativeSeaDeparture(it)
        }.groupBy { checkNotNull(it.productionOrigin).producerId }
        val priority = compareByDescending<MutableUnit> { it.position.y }.thenBy { it.updateKey }
        for ((producerId, departures) in byFactory) {
            if (departures.size < 2) continue
            val producer = units[producerId] ?: continue
            val building = producer.definition.building ?: continue
            val cells = BuildingTerrain.footprint(map, producer.position, building.footprint, building.anchor)
            val left = cells.minOf { it.first }.toDouble() * map.tileWidth
            val right = (cells.maxOf { it.first } + 1.0) * map.tileWidth
            val south = (cells.maxOf { it.second } + 1.0) * map.tileHeight
            val usingOutlet = departures.filter { unit ->
                val radius = UnitContact.boundingRadius(unit.definition.movementCollision)
                unit.position.y - radius < south && unit.position.x + radius > left && unit.position.x - radius < right
            }
            val leaders = mutableListOf<MutableUnit>()
            for (unit in usingOutlet.sortedWith(priority)) {
                if (leaders.any { UnitContact.shareLayer(unit, it) }) waiting += unit.unitId
                else leaders += unit
            }
        }
        return waiting
    }

    fun supportsSeaFactory(definition: UnitDefinition): Boolean {
        val building = definition.building ?: return false
        val t2 = definition.techLevel >= 2
        return definition.techLevel in 1..2 &&
            definition.production?.let {
                it.exitProfile == FactoryExitProfile.NATIVE_SEA &&
                    it.unitTypeIds.isNotEmpty() &&
                    it.unitTypeIds.distinct().size == it.unitTypeIds.size
            } == true &&
            (definition.build != null || (definition.className == "CustomUnitMetadata" && definition.construction != null)) &&
            definition.construction != null &&
            definition.radius > 0.0 && definition.maximumHealth != null &&
            definition.movement.type == MovementType.NONE &&
            definition.fogOfWarSightRange >= 0 && definition.combat == null && definition.mech == null &&
            definition.builder == null && definition.income == null && definition.pointDefense == null &&
            definition.rotor == null && definition.fixedUnderwaterTarget == null && definition.deathExplosion == null &&
            (!t2 || definition.upgrades == null) &&
            building.footprint.left <= 0 && building.footprint.right >= 0 &&
            building.footprint.top <= 0 && building.footprint.bottom >= 0
    }

    fun supportsAirFactory(definition: UnitDefinition): Boolean {
        val building = definition.building ?: return false
        val t2 = definition.techLevel >= 2
        return definition.techLevel in 1..2 &&
            definition.production?.let {
                it.exitProfile == FactoryExitProfile.NATIVE_AIR &&
                    it.unitTypeIds.isNotEmpty() &&
                    it.unitTypeIds.distinct().size == it.unitTypeIds.size
            } == true &&
            (definition.build != null || (definition.className == "CustomUnitMetadata" && definition.construction != null)) &&
            definition.construction != null &&
            definition.radius > 0.0 && definition.maximumHealth != null &&
            definition.movement.type == MovementType.NONE && definition.fogOfWarSightRange >= 0 &&
            definition.combat == null && definition.mech == null && definition.builder == null && definition.income == null &&
            definition.pointDefense == null &&
            (!t2 || definition.upgrades == null) &&
            definition.deathExplosion == null && definition.rotor == null &&
            building.footprint.left <= 0 && building.footprint.right >= 0 &&
            building.footprint.top <= 0 && building.footprint.bottom >= 0
    }

    fun supportsMechFactory(definition: UnitDefinition): Boolean {
        val building = definition.building ?: return false
        val t2 = definition.techLevel >= 2
        val coreV2Building = definition.className == "CustomUnitMetadata" && definition.construction != null
        return definition.techLevel in 1..2 &&
            definition.production?.let {
                it.exitProfile == FactoryExitProfile.CUSTOM_MECH &&
                    it.unitTypeIds.isNotEmpty() &&
                    it.unitTypeIds.distinct().size == it.unitTypeIds.size
            } == true &&
            (definition.build != null || coreV2Building) &&
            definition.construction != null &&
            definition.radius == 35.0 && definition.maximumHealth != null &&
            definition.movement.type == MovementType.NONE && definition.fogOfWarSightRange >= 15 &&
            definition.combat == null && definition.mech == null && definition.builder == null && definition.income == null &&
            definition.pointDefense == null &&
            (!t2 || definition.upgrades == null) &&
            definition.deathExplosion == null && definition.rotor == null &&
            (definition.directHitTargetKind == DirectHitTargetKind.ORDINARY ||
                (coreV2Building && definition.directHitTargetKind == DirectHitTargetKind.NATIVE_BUILDING)) &&
            definition.durability?.maxDamagePerHit == null &&
            building.footprint == BuildingFootprint(-1, -1, 1, 1) &&
            building.placementFootprint == BuildingFootprint(-1, -1, 1, 3) && building.anchor == null && !building.requiresResourcePool
    }

    fun mobileBirth(factory: MutableUnit, product: UnitDefinition, map: MapDefinition): FactoryBirth? {
        val width = map.widthTiles.toDouble() * map.tileWidth
        val height = map.heightTiles.toDouble() * map.tileHeight
        val radius = product.radius
        if (2 * radius > width || 2 * radius > height) return null
        val home = factory.position
        val blocking = map.blockingFor(product.movement.type)
        val center = Position(home.x.coerceIn(radius, width - radius), home.y.coerceIn(radius, height - radius))
        val headings = listOf(180.0, 90.0, -90.0, 0.0).map { ScreenPlane.normalize(factory.heading + it) }
        fun along(heading: Double, distance: Double): Position {
            val angle = Math.toRadians(heading)
            return Position(center.x + sin(angle) * distance, center.y - cos(angle) * distance)
        }
        fun eligible(point: Position): Boolean {
            if (!MapBounds.contains(width, height, point, radius)) return false
            if (product.movement.type == MovementType.AIR) return true
            val left = MapBounds.cell(point.x - radius, map.tileWidth, map.widthTiles)
            val right = MapBounds.cell(point.x + radius, map.tileWidth, map.widthTiles)
            val top = MapBounds.cell(point.y - radius, map.tileHeight, map.heightTiles)
            val bottom = MapBounds.cell(point.y + radius, map.tileHeight, map.heightTiles)
            return (left..right).all { x -> (top..bottom).none { y -> blocking.isBlocked(x, y) } }
        }
        val distance = factory.definition.radius + radius + 2.0
        val heading = headings.firstOrNull { eligible(along(it, distance)) }
            ?: return center.takeIf(::eligible)?.let { FactoryBirth(it, factory.heading, it, 30f, true) }
        val birth = along(heading, distance)
        val exit = along(heading, distance + 30.0).takeIf(::eligible) ?: birth
        return FactoryBirth(birth, heading, exit, 30f)
    }

    fun departingSeaFactoryCells(map: MapDefinition, unit: MutableUnit, producer: MutableUnit?,
                                 next: Position, shape: MovementCollisionShape,
                                 requireExitOrder: Boolean = true): Set<Pair<Int, Int>> =
        BuildingOverlapEscape.departingSeaFactoryCells(map, unit, producer, next, shape, requireExitOrder)

    fun departingOverlappedBuildingCells(
        map: MapDefinition,
        buildingTerrain: BuildingTerrain,
        spatialIndex: WorldSpatialIndex?,
        units: Map<String, MutableUnit>,
        unit: MutableUnit,
        next: Position,
        shape: MovementCollisionShape,
    ): Set<Pair<Int, Int>> =
        BuildingOverlapEscape.departingOverlappedBuildingCells(
            map = map,
            buildingTerrain = buildingTerrain,
            spatialIndex = spatialIndex,
            units = units,
            unit = unit,
            next = next,
            shape = shape,
        )

    fun birth(factory: MutableUnit, product: UnitDefinition, map: MapDefinition): FactoryBirth {
        if (factory.definition.production?.exitProfile == FactoryExitProfile.AUTHORED_MOBILE)
            return checkNotNull(mobileBirth(factory, product, map)) { "Mobile factory completed without a valid exit" }
        if (factory.definition.production?.exitProfile == FactoryExitProfile.NATIVE_EXPERIMENTAL) {
            val speed = product.movement.moveSpeed.toFloat()
            val protection = 70f + (if (speed < .75f) 30f else 0f) + (if (speed < .55f) 20f else 0f)
            return FactoryBirth(Position(factory.position.x, maxOf(factory.position.y + 5.0,
                factory.position.y - 100.0 + product.radius)), 180.0,
                Position(factory.position.x - 1.0, factory.position.y + factory.definition.radius * 3.0), protection)
        }
        if (factory.definition.production?.exitProfile == FactoryExitProfile.CUSTOM_NAUTILUS) {
            // Original custom F first writes world-axis offsets, then the general exit helper.
            val angle = factory.heading.toFloat() - 90f
            val side = if (factory.productionSide) -7f else 7f
            val x = factory.position.x.toFloat() + GroundMath.cos(angle) * 30f + GroundMath.cos(angle + 90f) * side
            val y = factory.position.y.toFloat() + GroundMath.sin(angle) * 30f + GroundMath.sin(angle + 90f) * side
            val candidates = listOf(x to y, x + 10f to y, x - 10f to y, x - 20f to y + 10f, x - 20f to y - 10f)
            val blocking = map.blockingFor(product.movement.type)
            val chosen = candidates.firstOrNull { (px, py) ->
                val column = (px / map.tileWidth).toInt(); val row = (py / map.tileHeight).toInt()
                column in 0 until map.widthTiles && row in 0 until map.heightTiles && !blocking.isBlocked(column, row)
            } ?: return FactoryBirth(Position(factory.position.x, factory.position.y + 30.0), 180.0,
                Position(factory.position.x - 1.0, factory.position.y + 90.0), 30f, true)
            val point = Position(chosen.first.toDouble(), chosen.second.toDouble())
            val away = angle + side
            return FactoryBirth(point, factory.heading,
                Position((chosen.first + GroundMath.cos(away) * 110f).toDouble(),
                    (chosen.second + GroundMath.sin(away) * 110f).toDouble()), 45f)
        }
        if (factory.definition.production?.exitProfile == FactoryExitProfile.NATIVE_SEA) {
            val speed = product.movement.moveSpeed.toFloat()
            val protection = 30f + (if (speed < .75f) 30f else 0f) + (if (speed < .55f) 20f else 0f)
            return FactoryBirth(Position(factory.position.x, maxOf(factory.position.y + 5.0,
                factory.position.y - 20.0 + product.radius)), 180.0,
                Position(factory.position.x - 1.0, factory.position.y + 135.0), protection)
        }
        if (factory.definition.production?.exitProfile != FactoryExitProfile.CUSTOM_MECH)
            return FactoryBirth(Position(factory.position.x, factory.position.y + 5.0), 180.0,
                Position(factory.position.x - 1.0, factory.position.y + 90.0), 30f)
        val side = if (factory.productionSide) -7.0 else 7.0
        val heading = ScreenPlane.normalize(factory.heading + 180.0)
        val forward = Math.toRadians(heading)
        val across = Math.toRadians(factory.heading + 90.0)
        val x = factory.position.x - sin(forward) + sin(across) * side
        val y = factory.position.y + cos(forward) - cos(across) * side
        val candidates = listOf(Position(x, y), Position(x + 10.0, y), Position(x - 10.0, y),
            Position(x - 20.0, y + 10.0), Position(x - 20.0, y - 10.0))
        val chosen = candidates.firstOrNull { point ->
            MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth, map.heightTiles.toDouble() * map.tileHeight,
                point, product.radius) && !map.blocking.isBlocked(
                MapBounds.cell(point.x, map.tileWidth, map.widthTiles), MapBounds.cell(point.y, map.tileHeight, map.heightTiles))
        }
        if (chosen == null) return FactoryBirth(Position(factory.position.x, factory.position.y - 1.0), 180.0,
            Position(factory.position.x - if (factory.productionSide) 0.0 else 1.0, factory.position.y + 120.0), 30f, true)
        val exitAngle = Math.toRadians(heading + side)
        return FactoryBirth(chosen, heading, Position(chosen.x + sin(exitAngle) * 120.0,
            chosen.y - cos(exitAngle) * 120.0), 45f)
    }
}

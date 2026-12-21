package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.PI


internal fun UnitContact.translationContact(unit: MutableUnit, requested: Position, spatialIndex: WorldSpatialIndex,
                               shifted: UnitContact.Adjustment? = null, ignoredIds: Set<String> = emptySet(),
                               included: ((MutableUnit) -> Boolean)? = null): UnitContact.Contact? {
    val start = unit.position
    if (start == requested || exemptsSingleUnitFactoryPhasing(unit)) return null
    val layer = layer(unit) ?: return null
    val forceStrict = spatialIndex.forceStrictHardHull
    val searchReach = unit.definition.hardBoundingRadius
    val driftX = requested.x - start.x
    val driftY = requested.y - start.y
    val driftLenSq = driftX * driftX + driftY * driftY
    val sweepX = abs(driftX)
    val sweepY = abs(driftY)
    var fraction = 1.0
    var bestSingle: UnitContact.Contact? = null
    val minX = minOf(start.x, requested.x) - searchReach
    val maxX = maxOf(start.x, requested.x) + searchReach
    val minY = minOf(start.y, requested.y) - searchReach
    val maxY = maxOf(start.y, requested.y) + searchReach
    val shiftedUnit = shifted?.unit
    var sawShifted = false
    val hasIgnored = ignoredIds.isNotEmpty()
    spatialIndex.forEachInBoundsUnordered(
        SpatialLayer.fromContact(layer),
        minX, maxX, minY, maxY,
        useBufferRadius = false,
    ) { other ->
        val otherCenter = if (shiftedUnit === other) shifted.position else other.position
        if (unit !== other && !exemptsPairForFactoryPhasing(unit, other, forceStrict, start, otherCenter)) {
            if (other === shiftedUnit) sawShifted = true
            if ((!hasIgnored || other.unitId !in ignoredIds) &&
                layer(other) == layer && (included == null || included(other))
            ) {
                val limit = pairHardCoreSweepFraction(
                    unit, other, start.x - otherCenter.x, start.y - otherCenter.y,
                    driftX, driftY, driftLenSq, sweepX, sweepY, forceStrict,
                )
                if (limit < 1.0) {
                    val current = bestSingle
                    if (current == null || limit < fraction ||
                        (limit == fraction && other.updateKey < current.blocker.updateKey)
                    ) {
                        fraction = limit
                        bestSingle = UnitContact.Contact(limit, other)
                    }
                }
            }
        }
        false
    }
    if (shiftedUnit != null && !sawShifted && shiftedUnit !== unit &&
        !exemptsPairForFactoryPhasing(unit, shiftedUnit, forceStrict, start, shifted.position) &&
        (!hasIgnored || shiftedUnit.unitId !in ignoredIds) &&
        layer(shiftedUnit) == layer && (included == null || included(shiftedUnit))
    ) {
        val otherCenter = shifted.position
        val limit = pairHardCoreSweepFraction(
            unit, shiftedUnit, start.x - otherCenter.x, start.y - otherCenter.y,
            driftX, driftY, driftLenSq, sweepX, sweepY, spatialIndex.forceStrictHardHull,
        )
        if (limit < 1.0) {
            val current = bestSingle
            if (current == null || limit < fraction ||
                (limit == fraction && shiftedUnit.updateKey < current.blocker.updateKey)
            ) {
                bestSingle = UnitContact.Contact(limit, shiftedUnit)
            }
        }
    }
    return bestSingle
}

internal fun UnitContact.translationContacts(unit: MutableUnit, requested: Position, spatialIndex: WorldSpatialIndex,
                                shifted: UnitContact.Adjustment? = null, ignoredIds: Set<String> = emptySet(),
                                included: ((MutableUnit) -> Boolean)? = null,
                                simultaneous: Boolean = false): List<UnitContact.Contact> {
    if (!simultaneous) {
        val single = translationContact(unit, requested, spatialIndex, shifted, ignoredIds, included)
        return if (single != null) listOf(single) else emptyList()
    }
    val start = unit.position
    if (start == requested || exemptsSingleUnitFactoryPhasing(unit)) return emptyList()
    val layer = layer(unit) ?: return emptyList()
    val forceStrict = spatialIndex.forceStrictHardHull
    val searchReach = unit.definition.hardBoundingRadius
    val driftX = requested.x - start.x
    val driftY = requested.y - start.y
    val driftLenSq = driftX * driftX + driftY * driftY
    val sweepX = abs(driftX)
    val sweepY = abs(driftY)
    val length = hypot(driftX, driftY)
    var fraction = 1.0
    var contacts: ArrayList<UnitContact.Contact>? = null
    val minX = minOf(start.x, requested.x) - searchReach
    val maxX = maxOf(start.x, requested.x) + searchReach
    val minY = minOf(start.y, requested.y) - searchReach
    val maxY = maxOf(start.y, requested.y) + searchReach
    val shiftedUnit = shifted?.unit
    var sawShifted = false
    val hasIgnored = ignoredIds.isNotEmpty()
    spatialIndex.forEachInBoundsUnordered(
        SpatialLayer.fromContact(layer),
        minX, maxX, minY, maxY,
        useBufferRadius = false,
    ) { other ->
        val otherCenter = if (shiftedUnit === other) shifted.position else other.position
        if (unit !== other && !exemptsPairForFactoryPhasing(unit, other, forceStrict, start, otherCenter)) {
            if (other === shiftedUnit) sawShifted = true
            if ((!hasIgnored || other.unitId !in ignoredIds) &&
                layer(other) == layer && (included == null || included(other))
            ) {
                val limit = pairHardCoreSweepFraction(
                    unit, other, start.x - otherCenter.x, start.y - otherCenter.y,
                    driftX, driftY, driftLenSq, sweepX, sweepY, forceStrict,
                )
                if (limit < 1.0) {
                    val list = contacts ?: ArrayList<UnitContact.Contact>(4).also { contacts = it }
                    val tol = positionRoundoff(start, otherCenter)
                    if (list.isEmpty()) {
                        fraction = limit
                        list.add(UnitContact.Contact(limit, other))
                    } else if (limit < fraction) {
                        fraction = limit
                        var wi = 0
                        for (ri in 0 until list.size) {
                            val existing = list[ri]
                            val c = if (shiftedUnit === existing.blocker) shifted.position else existing.blocker.position
                            if ((existing.fraction - fraction) * length <= positionRoundoff(start, c)) {
                                list[wi++] = existing
                            }
                        }
                        while (list.size > wi) list.removeAt(list.size - 1)
                        list.add(UnitContact.Contact(limit, other))
                    } else if ((limit - fraction) * length <= tol) {
                        list.add(UnitContact.Contact(limit, other))
                    }
                }
            }
        }
        false
    }
    if (shiftedUnit != null && !sawShifted && shiftedUnit !== unit &&
        !exemptsPairForFactoryPhasing(unit, shiftedUnit, forceStrict, start, shifted.position) &&
        (!hasIgnored || shiftedUnit.unitId !in ignoredIds) &&
        layer(shiftedUnit) == layer && (included == null || included(shiftedUnit))
    ) {
        val otherCenter = shifted.position
        val limit = pairHardCoreSweepFraction(
            unit, shiftedUnit, start.x - otherCenter.x, start.y - otherCenter.y,
            driftX, driftY, driftLenSq, sweepX, sweepY, spatialIndex.forceStrictHardHull,
        )
        if (limit < 1.0) {
            val list = contacts ?: ArrayList<UnitContact.Contact>(4).also { contacts = it }
            val tol = positionRoundoff(start, otherCenter)
            if (list.isEmpty()) {
                fraction = limit
                list.add(UnitContact.Contact(limit, shiftedUnit))
            } else if (limit < fraction) {
                fraction = limit
                var wi = 0
                for (ri in 0 until list.size) {
                    val existing = list[ri]
                    val c = if (shiftedUnit === existing.blocker) shifted.position else existing.blocker.position
                    if ((existing.fraction - fraction) * length <= positionRoundoff(start, c)) {
                        list[wi++] = existing
                    }
                }
                while (list.size > wi) list.removeAt(list.size - 1)
                list.add(UnitContact.Contact(limit, shiftedUnit))
            } else if ((limit - fraction) * length <= tol) {
                list.add(UnitContact.Contact(limit, shiftedUnit))
            }
        }
    }
    val list = contacts ?: return emptyList()
    // Order-independent final tie filter against global minimum fraction.
    if (list.size > 1) {
        var wi = 0
        for (ri in 0 until list.size) {
            val existing = list[ri]
            val c = if (shiftedUnit === existing.blocker) shifted.position else existing.blocker.position
            if ((existing.fraction - fraction) * length <= positionRoundoff(start, c)) {
                list[wi++] = existing
            }
        }
        while (list.size > wi) list.removeAt(list.size - 1)
        if (list.size > 1) list.sortBy { it.blocker.updateKey }
    }
    return list
}

internal fun UnitContact.clearsTerrain(unit: MutableUnit, shape: MovementCollisionShape, body: UnitContact.Body, target: Position,
                          map: MapDefinition, terrain: MovementType, ordinaryGrid: HullTerrainGrid,
                          ground: MapDefinition, units: Map<String, MutableUnit>): Boolean {
    // A paid birth can still overlap its producer after Stop or under factory congestion;
    // pressure may relieve that overlap while keeping underlying hard terrain and other buildings solid.
    val producerCells = unit.productionOrigin?.let { origin ->
        val producer = units[origin.producerId]
        if (producer?.alive != true ||
            producer.definition.building == null ||
            producer.definition.production == null ||
            !BuildingOverlapEscape.overlapsProducerFootprint(ground, null, unit, producer)
        ) {
            emptySet()
        } else {
            BuildingOverlapEscape.departingProducerFootprintCells(
                map = ground,
                unit = unit,
                producer = producer,
                next = target,
                shape = shape,
                requireExitOrderForSea = false,
            )
        }
    }.orEmpty()
    val grid = checkNotNull(BuildingOverlapEscape.leavingGrid(map, ground, terrain, producerCells, ordinaryGrid))
    if (shape is MovementCollisionShape.Circle && shape.radius > 0.0) {
        val r = shape.radius
        val sx = unit.position.x; val sy = unit.position.y
        val tx = target.x; val ty = target.y
        if (!MapBounds.contains(grid.width, grid.height, unit.position, r) ||
            !MapBounds.contains(grid.width, grid.height, target, r)
        ) return false
        // Zero-allocation open-field fast path: if no blocked tile intersects the swept AABB,
        // both the continuous circle sweep and endpoint overlap check are guaranteed clear.
        val hasAnyObstacle = grid.anyBlockedPrim(
            minOf(sx, tx) - r, maxOf(sx, tx) + r,
            minOf(sy, ty) - r, maxOf(sy, ty) + r,
        ) { _, _ -> true }
        if (!hasAnyObstacle) return true
        return CircularTerrain(r).resolve(grid, unit.position, target) == target &&
            !overlapsTerrain(body, target, grid)
    }
    if (shape is MovementCollisionShape.Rectangle) {
        val ax = CapsuleGeometry.spineAxisX(shape, unit.heading)
        val ay = CapsuleGeometry.spineAxisY(shape, unit.heading)
        val extentX = shape.halfSegment * abs(ax) + shape.capRadius
        val extentY = shape.halfSegment * abs(ay) + shape.capRadius
        val sx = unit.position.x; val sy = unit.position.y
        val tx = target.x; val ty = target.y
        if (sx - extentX < 0.0 || sx + extentX > grid.width || sy - extentY < 0.0 || sy + extentY > grid.height ||
            tx - extentX < 0.0 || tx + extentX > grid.width || ty - extentY < 0.0 || ty + extentY > grid.height
        ) return false
        val hasAnyObstacle = grid.anyBlockedPrim(
            minOf(sx, tx) - extentX, maxOf(sx, tx) + extentX,
            minOf(sy, ty) - extentY, maxOf(sy, ty) + extentY,
        ) { _, _ -> true }
        if (!hasAnyObstacle) return true
        return RectangularTerrain(shape, unit.heading).canReach(grid, unit.position, target) &&
            !overlapsTerrain(body, target, grid)
    }
    val traversed = MapBounds.contains(grid.width, grid.height, target, 0.0) &&
        TerrainMotion.resolve(map, unit.position, target, movementType = terrain) == target
    return traversed && !overlapsTerrain(body, target, grid)
}

internal fun UnitContact.withinSweptBoundsImpl(unit: MutableUnit, start: Position, end: Position, other: MutableUnit, pose: Position = other.position): Boolean {
    val radius = unit.definition.movementCollision.boundingRadius + other.definition.movementCollision.boundingRadius
    val dx = end.x - start.x
    val dy = end.y - start.y
    val x = pose.x - start.x
    val y = pose.y - start.y
    val lengthSquared = dx * dx + dy * dy
    val fraction = if (lengthSquared == 0.0) 0.0 else ((x * dx + y * dy) / lengthSquared).coerceIn(0.0, 1.0)
    return hypot(x - fraction * dx, y - fraction * dy) <= Math.nextUp(radius)
}

internal fun UnitContact.routeAroundImpl(unit: MutableUnit, occupants: List<MutableUnit>): RouteOccupancy? {
    val contactLayer = layer(unit) ?: return null
    return routeAroundLayer(unit, occupants.filter { layer(it) == contactLayer })
}

internal fun UnitContact.routeAroundLayerImpl(unit: MutableUnit, obstacles: List<MutableUnit>): RouteOccupancy? {
    if (obstacles.isEmpty()) return null
    val shape = unit.definition.movementCollision
    val n = obstacles.size
    val obsX = DoubleArray(n)
    val obsY = DoubleArray(n)
    val obsReach = DoubleArray(n)
    val obsShapes = arrayOfNulls<MovementCollisionShape>(n)
    val obsHeadings = DoubleArray(n)
    for (i in 0 until n) {
        val o = obstacles[i]
        val s = o.definition.movementCollision
        obsX[i] = o.position.x
        obsY[i] = o.position.y
        obsReach[i] = boundingRadius(s)
        obsShapes[i] = s
        obsHeadings[i] = o.heading
    }
    return RouteObstacles(shape, obsX, obsY, obsReach, obsShapes, obsHeadings)
}

internal class RouteObstacles(
    val shape: MovementCollisionShape,
    val obsX: DoubleArray,
    val obsY: DoubleArray,
    val obsReach: DoubleArray,
    val obsShapes: Array<MovementCollisionShape?>,
    val obsHeadings: DoubleArray,
) : RouteOccupancy {
    private val n = obsX.size
    private val shapeReach = UnitContact.boundingRadius(shape)
    private val obsBodies = Array(n) { UnitContact.Body(checkNotNull(obsShapes[it]), obsHeadings[it]) }
    private val circleBody = if (shape is MovementCollisionShape.Circle) UnitContact.Body(shape, 0.0) else null

    override val nearestBoundaryCount: Int get() = if (shape is MovementCollisionShape.Circle) n else 0
    override fun nearestBoundary(index: Int, target: Position, out: DoubleArray): Boolean {
        val moving = shape as? MovementCollisionShape.Circle ?: return false
        val circle = obsShapes[index] as? MovementCollisionShape.Circle ?: return false
        val ox = obsX[index]
        val oy = obsY[index]
        val dx = target.x - ox
        val dy = target.y - oy
        val length = hypot(dx, dy)
        if (length == 0.0) return false
        // Stay outside the hard Minkowski boundary under binary64 rounding.
        var reach = moving.radius + circle.radius
        repeat(8) { reach = Math.nextUp(reach) }
        out[0] = ox + dx * reach / length
        out[1] = oy + dy * reach / length
        return true
    }

    override fun allows(start: Position, target: Position, fromHeading: Double, toHeading: Double): Boolean =
        allowsAt(start, target.x, target.y, fromHeading, toHeading)

    override fun allowsAt(start: Position, x: Double, y: Double, fromHeading: Double, toHeading: Double): Boolean {
        val before = fromHeading
        val after = toHeading
        val sx = start.x
        val sy = start.y
        val tx = x
        val ty = y
        val minX = minOf(sx, tx) - shapeReach
        val maxX = maxOf(sx, tx) + shapeReach
        val minY = minOf(sy, ty) - shapeReach
        val maxY = maxOf(sy, ty) + shapeReach
        val driftX = tx - sx
        val driftY = ty - sy
        var movingBody = circleBody
        for (i in 0 until n) {
            val r = obsReach[i]
            val ox = obsX[i]
            val oy = obsY[i]
            // Exact swept+rotation AABB cull: shapeReach is the circumscribed disk of `shape` at any heading.
            if (ox + r < minX || ox - r > maxX || oy + r < minY || oy - r > maxY) continue
            val fixedShape = checkNotNull(obsShapes[i])
            if (shape is MovementCollisionShape.Rectangle && before != after) {
                val heading = when (fixedShape) {
                    is MovementCollisionShape.Circle -> RectangularTurn.againstCircle(
                        shape, fixedShape.radius,
                        Position(ox - sx, oy - sy), before, after,
                    )
                    is MovementCollisionShape.Rectangle -> RectangularTurn.againstRectangle(
                        shape, fixedShape,
                        Position(sx - ox, sy - oy), obsHeadings[i], before, after,
                    )
                }
                if (heading != after) return false
            }
            val moving = movingBody ?: UnitContact.Body(shape, after).also { movingBody = it }
            val fixedBody = obsBodies[i]
            if (driftX == 0.0 && driftY == 0.0) {
                if (moving.overlapsAt(fixedBody, sx - ox, sy - oy)) return false
            } else {
                if (moving.entryPrim(fixedBody, sx - ox, sy - oy, driftX, driftY, 1.0) != 1.0) return false
            }
        }
        return true
      }
}

internal fun UnitContact.canChangeHeightImpl(unit: MutableUnit, requested: Double, spatialIndex: WorldSpatialIndex,
                    map: MapDefinition, buildings: DynamicBuildingGrid?): Boolean {
    val current = layer(unit)
    val target = layer(unit, requested)
    if (current == target) return true
    val pose = unit.position
    val body = UnitContact.Body(unit.definition.movementCollision, unit.heading)
    // A large step between air and submerged depth still needs clearance at the surface.
    val crossesSurface = current == null && target == ContactLayer.SUBMERGED || target == null && current == ContactLayer.SUBMERGED
    if (target == null && !crossesSurface) return true
    val candidates = ArrayList<MutableUnit>()
    if (target != null) {
        candidates.addAll(spatialIndex.queryBounds(
            SpatialLayer.fromContact(target),
            pose.x - body.reach, pose.x + body.reach,
            pose.y - body.reach, pose.y + body.reach,
        ))
    }
    if (crossesSurface && target != ContactLayer.SURFACE) {
        candidates.addAll(spatialIndex.queryBounds(
            SpatialLayer.SURFACE,
            pose.x - body.reach, pose.x + body.reach,
            pose.y - body.reach, pose.y + body.reach,
        ))
    }
    return canChangeHeight(unit, requested, candidates, map, buildings, forceStrict = spatialIndex.forceStrictHardHull)
}

internal fun UnitContact.canChangeHeightImpl(unit: MutableUnit, requested: Double, units: Collection<MutableUnit>,
                    map: MapDefinition, buildings: DynamicBuildingGrid?, forceStrict: Boolean = false): Boolean {
    val current = layer(unit)
    val target = layer(unit, requested)
    if (current == target) return true
    val pose = unit.position
    val body = UnitContact.Body(unit.definition.movementCollision, unit.heading)
    // A large step between air and submerged depth still needs clearance at the surface.
    val crossesSurface = current == null && target == ContactLayer.SUBMERGED || target == null && current == ContactLayer.SUBMERGED
    if (target == null && !crossesSurface) return true
    for (other in units) {
        if (other === unit) continue
        val otherLayer = layer(other) ?: continue
        if (otherLayer != target && !(crossesSurface && otherLayer == ContactLayer.SURFACE)) continue
        val offset = subtract(pose, other.position)
        val ownPairBody = UnitContact.Body(unit.definition.pairHardCoreShape(other.definition, forceStrict), unit.heading)
        val otherPairShape = other.definition.pairHardCoreShape(unit.definition, forceStrict)
        val reach = ownPairBody.reach + boundingRadius(otherPairShape)
        if (abs(offset.x) > reach || abs(offset.y) > reach) continue
        if (ownPairBody.overlaps(UnitContact.Body(otherPairShape, other.heading), offset)) return false
    }
    val buildingCells = buildings?.cells.orEmpty()
    if (current != null && (target != ContactLayer.SURFACE || buildingCells.isEmpty())) return true
    val movement = if (unit.amphibiousState == null) MovementType.LAND else MovementType.WATER
    val grid = HullTerrainGrid.authoritative(buildings?.collisionMap ?: map, movement)
    return !overlapsTerrain(body, pose, grid) { x, y -> current == null || (x to y) in buildingCells }
}

internal fun UnitContact.overlapsTerrain(body: UnitContact.Body, center: Position, grid: HullTerrainGrid,
                            includeCell: ((Int, Int) -> Boolean)? = null): Boolean {
    val tw = grid.tileWidth.toDouble()
    val th = grid.tileHeight.toDouble()
    val shape = body.shape
    if (shape is MovementCollisionShape.Rectangle) {
        val scale = maxOf(grid.width, grid.height, body.reach)
        val ax = body.spineAx
        val ay = body.spineAy
        val hs = body.spineHs
        val capR = body.spineCapR
        val boundR = body.reach
        return grid.anyBlockedPrim(center.x - boundR, center.x + boundR, center.y - boundR, center.y + boundR) { x, y ->
            if (includeCell != null && !includeCell(x, y)) return@anyBlockedPrim false
            val left = x * tw
            val top = y * th
            CapsuleGeometry.overlapsCapsuleAxisAlignedRectPrim(
                ax, ay, hs, capR, boundR, center.x, center.y, left, left + tw, top, top + th, scale,
            )
        }
    }
    return grid.anyBlockedPrim(center.x - body.reach, center.x + body.reach, center.y - body.reach, center.y + body.reach) { x, y ->
        if (includeCell != null && !includeCell(x, y)) return@anyBlockedPrim false
        val left = x * tw
        val top = y * th
        CapsuleGeometry.overlapsAxisAlignedRect(shape, center, body.heading, left, left + tw, top, top + th, 0.0)
    }
}


package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.MoveArrival
import com.rustedwarfare.reforge.core.sim.tactics.approach

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import java.util.Collections
import java.util.PriorityQueue


internal sealed interface HullRoute {
    val heading: Double
    fun arrival(terrain: HullTerrainGrid, start: Position, target: Position, from: Double): Double?

    data class Circle(
        val radius: Double,
        val boundaryRadius: Double = radius,
        val simplify: Boolean = true,
        val canTurnInPlace: Boolean = true,
        val minimumTurnRadius: Double = 0.0,
    ) : HullRoute {
        override val heading = 0.0
        override fun arrival(terrain: HullTerrainGrid, start: Position, target: Position, from: Double): Double? =
            if (CircularTerrain(radius, boundaryRadius).canReach(terrain, start, target)) heading else null
    }

    companion object {
        fun forUnit(
            unit: MutableUnit,
            maneuver: Boolean = false,
            tileWidth: Int = 20,
            tileHeight: Int = 20,
        ): HullRoute? = when (val shape = UnitLocomotion.terrainHull(unit, tileWidth, tileHeight)) {
            is MovementCollisionShape.Rectangle -> {
                val movement = UnitLocomotion.movement(unit)
                val useManeuver = maneuver && unit.mechState == null && !movement.slidingMode
                val hasMass = unit.definition.mass?.let { it.isFinite() && it > 0.0 } == true
                val fluidMedium = UnitLocomotion.isFluidOrHoverMedium(unit, movement)
                RectangularDeparture(
                    shape = shape,
                    heading = unit.heading,
                    reverse = !useManeuver && movement.reverseSpeedPercentage > 0.95,
                    maneuver = useManeuver,
                    allowsFluidLever = hasMass && fluidMedium,
                    originStart = unit.position,
                    canReverse = movement.reverseSpeedPercentage > 0.0 && !movement.canTurnInPlace,
                    canTurnInPlace = movement.canTurnInPlace,
                    minimumTurnRadius = if (!movement.canTurnInPlace) {
                        UnitLocomotion.minimumTurnRadius(movement.moveSpeed, movement.maxTurnSpeed)
                    } else 0.0,
                )
            }
            is MovementCollisionShape.Circle -> {
                val movement = UnitLocomotion.movement(unit)
                Circle(
                    radius = shape.radius,
                    boundaryRadius = maxOf(shape.radius, UnitLocomotion.boundaryRadius(unit)),
                    simplify = movement.type != com.rustedwarfare.reforge.core.content.MovementType.WATER,
                    canTurnInPlace = movement.canTurnInPlace,
                    minimumTurnRadius = if (!movement.canTurnInPlace) {
                        UnitLocomotion.minimumTurnRadius(movement.moveSpeed, movement.maxTurnSpeed)
                    } else 0.0,
                )
            }
            null -> null
        }

        fun forUnit(unit: MutableUnit, map: MapDefinition, maneuver: Boolean = false): HullRoute? =
            forUnit(unit, maneuver, map.tileWidth, map.tileHeight)
    }
}

internal data class RectangularDeparture(
    val shape: MovementCollisionShape.Rectangle,
    override val heading: Double,
    val reverse: Boolean,
    val maneuver: Boolean = false,
    val allowsFluidLever: Boolean = false,
    val originStart: Position? = null,
    val canReverse: Boolean = reverse,
    val canTurnInPlace: Boolean = true,
    val minimumTurnRadius: Double = 0.0,
) : HullRoute {
    fun canLeverAt(point: Position): Boolean =
        allowsFluidLever && shape.halfSegment > 0.0 && originStart != null &&
            ScreenPlane.distanceSquared(point, originStart) <= 1.0

    /**
     * Guardrail 2 (SPEC §4.2.2): Reverse departure during path planning is strictly restricted
     * to backing out of the initial start pocket around [originStart] (`<= 3.0x` hull length and
     * still aligned within `<= 50°` of initial [heading]), preventing global `(col, row, heading, reverse)`
     * search-tree state explosion or mid-route reverse legs after forward travel.
     */
    fun canReverseDepartAt(point: Position, currentHeading: Double = heading): Boolean {
        if (!canReverse || originStart == null) return false
        val departRadius = maxOf(shape.length, shape.width) * 3.0
        return ScreenPlane.distanceSquared(point, originStart) <= departRadius * departRadius &&
            kotlin.math.abs(ScreenPlane.difference(currentHeading, heading)) <= 50.0
    }

    fun headingTowards(start: Position, target: Position, current: Double): Double {
        if (start == target) return current
        val direct = ScreenPlane.desired(start, target)
        return if (reverse && kotlin.math.abs(ScreenPlane.difference(direct, current)) > 100.0)
            ScreenPlane.normalize(direct + 180.0) else direct
    }

    override fun arrival(terrain: HullTerrainGrid, start: Position, target: Position, from: Double): Double? =
        arrivalHeading(terrain, start, target, from).takeUnless { it.isNaN() }

    /** All valid simulation headings are finite. NaN denotes a blocked leg. */
    fun arrivalHeading(terrain: HullTerrainGrid, start: Position, target: Position, from: Double): Double {
        val to = headingTowards(start, target, from)
        val reach = shape.boundingRadius
        val minX = minOf(start.x, target.x) - reach
        val maxX = maxOf(start.x, target.x) + reach
        val minY = minOf(start.y, target.y) - reach
        val maxY = maxOf(start.y, target.y) + reach
        if (minX >= 0.0 && maxX <= terrain.width && minY >= 0.0 && maxY <= terrain.height &&
            !terrain.anyBlockedPrim(minX, maxX, minY, maxY) { _, _ -> true }
        ) {
            return to
        }
        val hull = terrain.rectangle(shape, to)
        if (hull.canReach(terrain, start, target) &&
            RectangularTurn.resolve(terrain, shape, start, from, to) == to
        ) {
            return to
        }
        if (canLeverAt(start) && UnitContact.poseFits(shape, start, from, terrain)) {
            val ax = CapsuleGeometry.spineAxisX(shape, from)
            val ay = CapsuleGeometry.spineAxisY(shape, from)
            val rx = -ay
            val ry = ax
            val startHull = terrain.rectangle(shape, from)
            val maxShift = shape.halfSegment + 2.0
            for (side in 0..1) {
                val sign = if (side == 0) 1.0 else -1.0
                val leverStart = Position(start.x + rx * sign * maxShift, start.y + ry * sign * maxShift)
                if (!startHull.canReach(terrain, start, leverStart)) continue
                if (!UnitContact.poseFits(shape, leverStart, from, terrain)) continue
                val leverTo = headingTowards(leverStart, target, from)
                if (!UnitContact.poseFits(shape, leverStart, leverTo, terrain)) continue
                if (RectangularTurn.resolve(terrain, shape, leverStart, from, leverTo) != leverTo) continue
                val leverHull = terrain.rectangle(shape, leverTo)
                if (leverHull.canReach(terrain, leverStart, target)) {
                    // The turn offset is not a waypoint. The published leg still starts
                    // at the original center, so its clearance disk must pass as well.
                    if (!CircularTerrain(shape.capRadius).canReach(terrain, start, target)) return Double.NaN
                    return to
                }
            }
        }
        if (canReverseDepartAt(start, from) && start != target) {
            val direct = ScreenPlane.desired(start, target)
            if (kotlin.math.abs(ScreenPlane.difference(direct, from)) > 100.0) {
                val revHeading = ScreenPlane.normalize(direct + 180.0)
                val revHull = terrain.rectangle(shape, revHeading)
                if (revHull.canReach(terrain, start, target) &&
                    RectangularTurn.resolve(terrain, shape, start, from, revHeading) == revHeading
                ) {
                    return revHeading
                }
            }
        }
        return Double.NaN
    }
}

internal object TileCenters {
    fun point(map: PlanningTerrain, col: Int, row: Int): Position =
        Position((col + 0.5) * map.tileWidth, (row + 0.5) * map.tileHeight)
}

internal object PlanningCenterTerrain {
    fun intersects(map: PlanningTerrain, position: Position, radius: Double): Boolean =
        !MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth,
            map.heightTiles.toDouble() * map.tileHeight, position, radius) ||
        map.isBlocked(MapBounds.cell(position.x, map.tileWidth, map.widthTiles),
            MapBounds.cell(position.y, map.tileHeight, map.heightTiles))
}

internal object CenterTerrain {
    fun intersects(map: MapDefinition, position: Position, movementType: com.rustedwarfare.reforge.core.content.MovementType): Boolean =
        map.blockingFor(movementType)
            .isBlocked(MapBounds.cell(position.x, map.tileWidth, map.widthTiles),
            MapBounds.cell(position.y, map.tileHeight, map.heightTiles))
}

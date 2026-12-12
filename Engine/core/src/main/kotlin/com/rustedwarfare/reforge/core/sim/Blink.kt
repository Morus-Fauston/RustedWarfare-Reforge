package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.content.BlinkProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import kotlin.math.floor
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

object BlinkTarget {
    fun cell(point: Position, map: MapDefinition): Pair<Int, Int> =
        floor(point.x.toFloat() / map.tileWidth).toInt() to floor(point.y.toFloat() / map.tileHeight).toInt()

    fun check(source: Position, point: Position, range: Double, map: MapDefinition): SimulationError? =
        checkAuthorized(source, point, range, map) { col, row -> map.hoverBlocking.isBlocked(col, row) }

    internal fun checkAuthorized(
        source: Position,
        point: Position,
        range: Double,
        map: MapDefinition,
        isCellBlocked: (Int, Int) -> Boolean,
    ): SimulationError? {
        val x = point.x.toFloat()
        val y = point.y.toFloat()
        if (!x.isFinite() || !y.isFinite()) return SimulationError("invalid-action-target", "Ground target must be finite")
        if (GroundMath.square(x, y, source.x.toFloat(), source.y.toFloat()) > range * range)
            return SimulationError("action-target-out-of-range", "Location too far")
        val (column, row) = cell(point, map)
        if (column !in 0 until map.widthTiles || row !in 0 until map.heightTiles || isCellBlocked(column, row))
            return SimulationError("action-target-impassable", "Invalid map location (must be passable by HOVER)")
        return null
    }
}

internal object Blink {
    fun validateTarget(source: Position, point: Position, profile: BlinkProfile, collision: MapDefinition): SimulationError? =
        BlinkTarget.check(source, point, profile.range, collision)

    fun validateAuthorizedTarget(
        source: Position,
        point: Position,
        profile: BlinkProfile,
        map: MapDefinition,
        isCellBlocked: (Int, Int) -> Boolean,
    ): SimulationError? = BlinkTarget.checkAuthorized(source, point, profile.range, map, isCellBlocked)

    fun uiCooldown(ticks: Double): Int = CustomUnitActions.BlinkEffect.uiCooldown(ticks)

    fun teleport(
        state: StepState,
        unit: MutableUnit,
        target: Position,
        authoritativeCollisionMap: MapDefinition? = null,
        extraPlacementAllowed: ((Position) -> Boolean)? = null,
    ) = CustomUnitActions.BlinkEffect.executeTeleport(state, unit, target, authoritativeCollisionMap, extraPlacementAllowed)
}

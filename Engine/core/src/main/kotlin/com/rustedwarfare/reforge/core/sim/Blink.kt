package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlinkProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import kotlin.math.ceil
import kotlin.math.floor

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

    fun uiCooldown(ticks: Double) = ceil(maxOf(0.0, ticks) * 1000.0 / 60.0).toInt()

    fun teleport(state: StepState, unit: MutableUnit, target: Position, authoritativeCollisionMap: MapDefinition? = null) {
        if (authoritativeCollisionMap != null) {
            val (column, row) = BlinkTarget.cell(target, authoritativeCollisionMap)
            if (column !in 0 until authoritativeCollisionMap.widthTiles ||
                row !in 0 until authoritativeCollisionMap.heightTiles ||
                authoritativeCollisionMap.hoverBlocking.isBlocked(column, row)
            ) {
                state.pendingEvents += Event("unit-action-blink-blocked", unit.unitId)
                return
            }
        }
        val source = unit.position
        val dx = target.x - source.x
        val dy = target.y - source.y
        unit.position = target
        state.spatialIndex.relocate(unit)
        unit.mechState = unit.mechState?.let { gait ->
            gait.copy(
                feet = immutable(
                    gait.feet.map { foot ->
                        foot.copy(position = Position(foot.position.x + dx, foot.position.y + dy))
                    },
                ),
                gaitPosition = unit.position,
            )
        }
        for (id in unit.attachmentIds.values) {
            val child = state.units.getValue(id)
            UnitAttachments.synchronize(unit, child, checkNotNull(child.attachment).slot)
            state.spatialIndex.relocate(child)
        }
        state.temporaryVision = state.temporaryVision + TemporaryVision(unit.ownerPlayerId, source)
        state.pendingEvents += Event("teleported", unit.unitId)
    }
}

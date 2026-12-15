package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.PlanningSegmentClearance
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sqrt

internal data class CohortReceptionStatus(
    val receptionRadius: Double,
    val effectiveMembers: List<MutableUnit>,
    val arrivedEffectiveCount: Int,
    val unreachableUnitIds: Set<String>,
)

/**
 * Shared connected-domain reception evaluator for both collective patrol rotation (`ENG-P032-002`)
 * and explicit rally wait gates (`ENG-P032-003`).
 *
 * Prevents false arrivals across walls/rivers or via centroid averaging when a squad is split.
 */
internal object CohortReceptionEvaluator {
    private const val MIN_RECEPTION_RADIUS = 75.0
    private const val MAX_RECEPTION_RADIUS = 260.0

    fun computeReceptionRadius(members: Collection<MutableUnit>): Double {
        if (members.isEmpty()) return MIN_RECEPTION_RADIUS
        var totalArea = 0.0
        for (u in members) {
            val r = UnitTacticalCapabilities.extract(u.definition).outerRadius
            totalArea += PI * r * r
        }
        val eqRadius = sqrt(totalArea / PI)
        return (eqRadius * 1.45 + 28.0).coerceIn(MIN_RECEPTION_RADIUS, MAX_RECEPTION_RADIUS)
    }

    fun isUnitInConnectedReceptionZone(
        context: SimulationContext,
        unit: MutableUnit,
        anchor: Position,
        map: MapDefinition,
        receptionRadius: Double,
    ): Boolean {
        val dx = unit.position.x - anchor.x
        val dy = unit.position.y - anchor.y
        if (hypot(dx, dy) > receptionRadius) return false
        val mt = unit.definition.movement.type
        if (mt == MovementType.AIR) return true
        val terrain = context.planningTerrainFor(unit, map)
        val anchorCell = resolveConnectedAnchorCell(terrain, anchor, map) ?: return false
        val uCol = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles)
        val uRow = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles)
        if (!terrain.isCellConnected(uCol, uRow, anchorCell.first, anchorCell.second)) return false
        val anchorCenter = Position(
            (anchorCell.first + 0.5) * map.tileWidth,
            (anchorCell.second + 0.5) * map.tileHeight,
        )
        return PlanningSegmentClearance.allows(terrain, unit.position, anchorCenter, 1.0)
    }

    fun isUnitGloballyDisconnected(
        context: SimulationContext,
        unit: MutableUnit,
        anchor: Position,
        map: MapDefinition,
    ): Boolean {
        val mt = unit.definition.movement.type
        if (mt == MovementType.AIR || mt == MovementType.NONE) return false
        if (unit.birthRemaining > 0f || unit.carriedBy != null) return false
        val terrain = context.planningTerrainFor(unit, map)
        val anchorCell = resolveConnectedAnchorCell(terrain, anchor, map) ?: return true
        val uCol = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles)
        val uRow = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles)
        return !terrain.isCellConnected(uCol, uRow, anchorCell.first, anchorCell.second)
    }

    fun evaluate(
        context: SimulationContext,
        mission: CohortMissionRecord,
        anchor: Position,
        activeUnits: List<MutableUnit>,
        map: MapDefinition,
    ): CohortReceptionStatus {
        val radius = computeReceptionRadius(activeUnits)
        val effective = ArrayList<MutableUnit>(activeUnits.size)
        var arrivedCount = 0

        for (i in 0 until activeUnits.size) {
            val u = activeUnits[i]
            if (u.unitId in mission.unreachableUnitIds) continue
            if (isUnitGloballyDisconnected(context, u, anchor, map)) {
                mission.unreachableUnitIds.add(u.unitId)
                continue
            }
            effective.add(u)
            val alreadyArrived = u.unitId in mission.arrivedUnitIds
            val inZone = isUnitInConnectedReceptionZone(context, u, anchor, map, radius)
            if (inZone && !alreadyArrived) {
                mission.recordRealArrival(u.unitId)
            }
            if (alreadyArrived || inZone) {
                arrivedCount++
            }
        }

        return CohortReceptionStatus(
            receptionRadius = radius,
            effectiveMembers = effective,
            arrivedEffectiveCount = arrivedCount,
            unreachableUnitIds = mission.unreachableUnitIds,
        )
    }

    private fun resolveConnectedAnchorCell(
        terrain: PlanningTerrain,
        anchor: Position,
        map: MapDefinition,
    ): Pair<Int, Int>? {
        val col = MapBounds.cell(anchor.x, map.tileWidth, map.widthTiles)
        val row = MapBounds.cell(anchor.y, map.tileHeight, map.heightTiles)
        if (terrain.componentId(col, row, 1) > 0) return col to row
        for (r in 1..3) {
            for (dr in -r..r) {
                for (dc in -r..r) {
                    val c = col + dc
                    val rr = row + dr
                    if (c in 0 until map.widthTiles && rr in 0 until map.heightTiles && terrain.componentId(c, rr, 1) > 0) {
                        return c to rr
                    }
                }
            }
        }
        return null
    }
}

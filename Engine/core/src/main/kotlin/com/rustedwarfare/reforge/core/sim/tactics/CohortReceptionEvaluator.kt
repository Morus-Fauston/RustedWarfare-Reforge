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
    val currentlyInZoneEffectiveCount: Int,
    val unreachableUnitIds: Set<String>,
)

/**
 * Shared connected-domain reception evaluator for collective patrol leg rotation
 * and explicit rally wait gates.
 *
 * - Prevents false arrivals across walls/rivers or via centroid averaging when a squad is split.
 * - Supports both shared-waypoint patrols and wide multi-slot formation patrols (each member
 *   evaluated against its own slot anchor without using unit 0's slot as the whole-squad center).
 * - Dynamically re-evaluates temporary reachability when terrain/knowledge changes.
 */
internal object CohortReceptionEvaluator {
    private const val MIN_RECEPTION_RADIUS = 75.0
    // Must scale cleanly for 500-unit mass cohorts (500 standard-hull tanks occupy ~380-420 px radius)
    // while keeping small/medium standard-hull cohorts (r ~ 11-12) below this cap via `eqRadius * 1.45 + 28`;
    // large hulls (e.g. r = 36) scale proportionally with boundingRadius under the same area formula.
    private const val MAX_RECEPTION_RADIUS = 480.0

    fun computeReceptionRadius(members: Collection<MutableUnit>): Double {
        if (members.isEmpty()) return MIN_RECEPTION_RADIUS
        var totalArea = 0.0
        for (u in members) {
            val r = u.definition.movementCollision.boundingRadius.coerceAtLeast(6.0)
            totalArea += PI * r * r
        }
        val eqRadius = sqrt(totalArea / PI)
        return (eqRadius * 1.45 + 28.0).coerceIn(MIN_RECEPTION_RADIUS, MAX_RECEPTION_RADIUS)
    }

    fun slotReceptionRadius(unit: MutableUnit): Double {
        val r = unit.definition.movementCollision.boundingRadius.coerceAtLeast(6.0)
        return (r * 2.4 + 14.0).coerceIn(36.0, 96.0)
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
        val clearanceR = minOf(context.routeRadius(unit), 10.0).coerceAtLeast(1.0)
        return PlanningSegmentClearance.allows(terrain, unit.position, anchorCenter, clearanceR)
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
        val mapW = map.widthTiles.toDouble() * map.tileWidth
        val mapH = map.heightTiles.toDouble() * map.tileHeight
        if (!anchor.x.isFinite() || !anchor.y.isFinite() || !MapBounds.contains(mapW, mapH, anchor, 0.0)) {
            return true
        }
        val terrain = context.planningTerrainFor(unit, map)
        val anchorCell = resolveConnectedAnchorCell(terrain, anchor, map) ?: return true
        val uCol = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles)
        val uRow = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles)
        return !terrain.isCellConnected(uCol, uRow, anchorCell.first, anchorCell.second)
    }

    fun terrainRevisionKey(context: SimulationContext, unit: MutableUnit): Long =
        context.plannedKnowledgeRevision(unit) xor (context.plannedBuildingRevision(unit) shl 16)

    fun evaluate(
        context: SimulationContext,
        mission: CohortMissionRecord,
        sharedAnchor: Position,
        activeUnits: List<MutableUnit>,
        map: MapDefinition,
        perUnitAnchors: Map<String, Position>? = null,
    ): CohortReceptionStatus {
        val usePerUnitSlots = !perUnitAnchors.isNullOrEmpty()
        val effective = ArrayList<MutableUnit>(activeUnits.size)
        val targetByUnit = HashMap<String, Position>(activeUnits.size * 2)

        for (i in 0 until activeUnits.size) {
            val u = activeUnits[i]
            val target = if (usePerUnitSlots) {
                perUnitAnchors[u.unitId] ?: u.taskQueue.head?.target ?: sharedAnchor
            } else {
                sharedAnchor
            }
            targetByUnit[u.unitId] = target
            val revKey = terrainRevisionKey(context, u)
            val prevTempRev = mission.tempBlockedRevisionByUnit[u.unitId]
            if (prevTempRev != null && prevTempRev != revKey) {
                mission.tempBlockedRevisionByUnit.remove(u.unitId)
                mission.unreachableUnitIds.remove(u.unitId)
            }
            val disconnected = isUnitGloballyDisconnected(context, u, target, map)
            if (disconnected || u.unitId in mission.tempBlockedRevisionByUnit) {
                mission.unreachableUnitIds.add(u.unitId)
                mission.currentlyInZoneUnitIds.remove(u.unitId)
                continue
            }
            mission.unreachableUnitIds.remove(u.unitId)
            effective.add(u)
        }

        val sharedRadius = if (usePerUnitSlots) MIN_RECEPTION_RADIUS else computeReceptionRadius(effective)
        var arrivedCount = 0
        var inZoneCount = 0

        for (i in 0 until effective.size) {
            val u = effective[i]
            val target = targetByUnit.getValue(u.unitId)
            val r = if (usePerUnitSlots) slotReceptionRadius(u) else sharedRadius
            val alreadyArrived = u.unitId in mission.arrivedUnitIds
            val inZone = isUnitInConnectedReceptionZone(context, u, target, map, r)
            if (inZone) {
                mission.currentlyInZoneUnitIds.add(u.unitId)
                inZoneCount++
                if (!alreadyArrived) {
                    mission.recordRealArrival(u.unitId)
                }
            } else {
                mission.currentlyInZoneUnitIds.remove(u.unitId)
            }
            if (alreadyArrived || inZone) {
                arrivedCount++
            }
        }

        return CohortReceptionStatus(
            receptionRadius = sharedRadius,
            effectiveMembers = effective,
            arrivedEffectiveCount = arrivedCount,
            currentlyInZoneEffectiveCount = inZoneCount,
            unreachableUnitIds = mission.unreachableUnitIds,
        )
    }

    internal fun resolveConnectedAnchorCell(
        terrain: PlanningTerrain,
        anchor: Position,
        map: MapDefinition,
    ): Pair<Int, Int>? {
        val col = MapBounds.cell(anchor.x, map.tileWidth, map.widthTiles)
        val row = MapBounds.cell(anchor.y, map.tileHeight, map.heightTiles)
        if (terrain.componentId(col, row, 1) > 0) return col to row
        var bestCol = -1
        var bestRow = -1
        var bestDistSq = Double.POSITIVE_INFINITY
        for (r in 1..3) {
            for (dr in -r..r) {
                for (dc in -r..r) {
                    if (kotlin.math.abs(dr) != r && kotlin.math.abs(dc) != r) continue
                    val c = col + dc
                    val rr = row + dr
                    if (c in 0 until map.widthTiles && rr in 0 until map.heightTiles && terrain.componentId(c, rr, 1) > 0) {
                        val cx = (c + 0.5) * map.tileWidth
                        val cy = (rr + 0.5) * map.tileHeight
                        val d2 = (cx - anchor.x) * (cx - anchor.x) + (cy - anchor.y) * (cy - anchor.y)
                        if (d2 < bestDistSq) {
                            bestDistSq = d2
                            bestCol = c
                            bestRow = rr
                        }
                    }
                }
            }
            if (bestCol >= 0) return bestCol to bestRow
        }
        return null
    }
}

package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.navigation.HullRoute
import com.rustedwarfare.reforge.core.navigation.HullTerrainGrid
import com.rustedwarfare.reforge.core.navigation.MotionContract
import com.rustedwarfare.reforge.core.navigation.PlanningSegmentClearance
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Touchdown friendly-yield coordinator extracted from [BlueprintWorkScheduler].
 *
 * Detects mobile units overlapping a construction blueprint's placement cells at touchdown and
 * issues short-range, navigation-validated yield moves to idle displaceable friendlies.
 */
internal class BlueprintTouchdownYielder(private val context: SimulationContext) {
    fun checkAndYieldTouchdownBlockers(
        worker: MutableUnit,
        blueprintId: String,
        buildingPos: Position,
        buildingDef: UnitDefinition,
        placementCells: Set<Pair<Int, Int>>,
        input: Scenario,
        stepIndex: Long,
    ): BlueprintWorkScheduler.TouchdownClearanceResult {
        if (placementCells.isEmpty()) {
            worker.resetTouchdownYieldWait()
            return BlueprintWorkScheduler.TouchdownClearanceResult.CLEAR
        }
        val map = input.map
        var minCol = Int.MAX_VALUE
        var maxCol = Int.MIN_VALUE
        var minRow = Int.MAX_VALUE
        var maxRow = Int.MIN_VALUE
        for ((c, r) in placementCells) {
            if (c < minCol) minCol = c
            if (c > maxCol) maxCol = c
            if (r < minRow) minRow = r
            if (r > maxRow) maxRow = r
        }
        val rectMinX = minCol * map.tileWidth.toDouble()
        val rectMaxX = (maxCol + 1) * map.tileWidth.toDouble()
        val rectMinY = minRow * map.tileHeight.toDouble()
        val rectMaxY = (maxRow + 1) * map.tileHeight.toDouble()
        val rectCenterX = (rectMinX + rectMaxX) * 0.5
        val rectCenterY = (rectMinY + rectMaxY) * 0.5
        val halfW = (rectMaxX - rectMinX) * 0.5
        val halfH = (rectMaxY - rectMinY) * 0.5
        val queryRadius = hypot(halfW, halfH) + 64.0

        val state = context.currentStepState
        val isWaterSite = isWaterFoundationBuilding(buildingDef)
        val blockers = ArrayList<MutableUnit>(4)
        state.spatialIndex.forEachInAllLayersCenterBoxUnordered(Position(rectCenterX, rectCenterY), queryRadius) { other ->
            if (other === worker || !other.alive || other.reclaimed ||
                other.carriedBy != null || other.attachment != null
            ) return@forEachInAllLayersCenterBoxUnordered
            if (other.definition.building != null) return@forEachInAllLayersCenterBoxUnordered
            if (other.ownerPlayerId == worker.ownerPlayerId &&
                other.headTask?.kind == UnitTaskKind.BUILD &&
                other.headTask?.blueprintId == blueprintId
            ) return@forEachInAllLayersCenterBoxUnordered
            val otherMoveType = UnitLocomotion.movement(other).type
            if (otherMoveType == MovementType.AIR || other.height >= 5.0) return@forEachInAllLayersCenterBoxUnordered
            if (!isWaterSite && UnitLocomotion.isSubmerged(other)) return@forEachInAllLayersCenterBoxUnordered

            val nearX = other.position.x.coerceIn(rectMinX, rectMaxX)
            val nearY = other.position.y.coerceIn(rectMinY, rectMaxY)
            val dx = other.position.x - nearX
            val dy = other.position.y - nearY
            val clearanceR = (other.definition.radius - 1.0).coerceAtLeast(1.0)
            if (dx * dx + dy * dy < clearanceR * clearanceR) {
                blockers.add(other)
            }
        }
        if (blockers.isEmpty()) {
            worker.resetTouchdownYieldWait()
            return BlueprintWorkScheduler.TouchdownClearanceResult.CLEAR
        }

        if (worker.touchdownYieldWaitStartStep < 0L || worker.touchdownYieldWaitBlueprintId != blueprintId) {
            worker.touchdownYieldWaitStartStep = stepIndex
            worker.touchdownYieldWaitBlueprintId = blueprintId
        }
        if (stepIndex - worker.touchdownYieldWaitStartStep >= BlueprintWorkScheduler.TOUCHDOWN_YIELD_TIMEOUT_STEPS) {
            worker.resetTouchdownYieldWait()
            return BlueprintWorkScheduler.TouchdownClearanceResult.TIMED_OUT_BLOCKED
        }

        blockers.sortBy { it.unitId }
        val baseOutRadius = hypot(halfW, halfH)
        for (i in 0 until blockers.size) {
            val u = blockers[i]
            val canYield = u.ownerPlayerId == worker.ownerPlayerId &&
                u.tasks.isEmpty() &&
                u.moveTarget == null &&
                !u.holdPosition &&
                context.canDisplaceInContact(u)
            if (!canYield) continue

            val escape = sampleYieldEscapePosition(
                unit = u,
                rectMinX = rectMinX,
                rectMaxX = rectMaxX,
                rectMinY = rectMinY,
                rectMaxY = rectMaxY,
                rectCenterX = rectCenterX,
                rectCenterY = rectCenterY,
                baseOutRadius = baseOutRadius,
                map = map,
            ) ?: continue

            state.movePlanning.cancel(u.unitId)
            state.pendingFlowStart.remove(u.unitId)
            u.attackCommand = null
            u.tacticalCombatTargetId = null
            u.bomberApproach = null
            val yieldActionId = "bp-yield:${u.unitId}:$stepIndex"
            val task = UnitTask(
                kind = UnitTaskKind.MOVE,
                actionId = yieldActionId,
                target = escape,
                atStep = stepIndex,
            )
            u.taskQueue = UnitTaskQueue().append(task)
            u.updateNavigation {
                it.bindCommandTarget(
                    target = escape,
                    originMoveId = yieldActionId,
                    originAtStep = stepIndex,
                    contract = MotionContract.pointMove(escape),
                )
            }
            u.adoptRoute(
                points = listOf(escape),
                logicalTarget = escape,
                knowledgeRevision = context.plannedKnowledgeRevision(u),
                buildingRevision = context.plannedBuildingRevision(u),
            )
            state.landingOccupancy.update(u)
        }
        return BlueprintWorkScheduler.TouchdownClearanceResult.RETRY_WAIT
    }

    private fun sampleYieldEscapePosition(
        unit: MutableUnit,
        rectMinX: Double,
        rectMaxX: Double,
        rectMinY: Double,
        rectMaxY: Double,
        rectCenterX: Double,
        rectCenterY: Double,
        baseOutRadius: Double,
        map: MapDefinition,
    ): Position? {
        val movementType = UnitLocomotion.movement(unit).type
        val terrain = context.planningTerrainFor(unit, map, movementType)
        val hullGrid = HullTerrainGrid.authorized(terrain)
        val shape: MovementCollisionShape = unit.definition.movementCollision
        val routeR = context.routeRadius(unit)
        val hullRoute = if (shape is MovementCollisionShape.Circle) null else HullRoute.forUnit(unit, map)
        val uCol = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles)
        val uRow = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles)
        val mapW = map.widthTiles.toDouble() * map.tileWidth
        val mapH = map.heightTiles.toDouble() * map.tileHeight
        val pad = maxOf(unit.definition.radius * 1.6 + 10.0, 24.0)
        val baseAngle = atan2(unit.position.y - rectCenterY, unit.position.x - rectCenterX)
        val ringScales = doubleArrayOf(1.0, 1.45, 2.0)

        for (rs in ringScales) {
            val dist = baseOutRadius + pad * rs
            for (step in 0 until 16) {
                val signedOffset = if (step == 0) 0 else if (step % 2 == 1) (step + 1) / 2 else -(step / 2)
                val angle = baseAngle + signedOffset * (PI / 8.0)
                val cx = rectCenterX + cos(angle) * dist
                val cy = rectCenterY + sin(angle) * dist
                val candidate = Position(cx, cy)
                if (!MapBounds.contains(mapW, mapH, candidate, routeR)) continue
                val nearX = cx.coerceIn(rectMinX, rectMaxX)
                val nearY = cy.coerceIn(rectMinY, rectMaxY)
                val dx = cx - nearX
                val dy = cy - nearY
                val minClear = unit.definition.radius + 4.0
                if (dx * dx + dy * dy < minClear * minClear) continue

                val candCol = MapBounds.cell(cx, map.tileWidth, map.widthTiles)
                val candRow = MapBounds.cell(cy, map.tileHeight, map.heightTiles)
                if (!terrain.isCellConnected(uCol, uRow, candCol, candRow)) continue

                val heading = ScreenPlane.desired(unit.position, candidate)
                if (!UnitContact.poseFits(shape, candidate, heading, hullGrid)) continue
                val directClear = if (hullRoute == null) {
                    PlanningSegmentClearance.allows(terrain, unit.position, candidate, routeR)
                } else {
                    hullRoute.arrival(hullGrid, unit.position, candidate, heading) != null
                }
                if (directClear) {
                    return candidate
                }
            }
        }
        return null
    }

    internal companion object {
        internal fun isWaterFoundationBuilding(definition: UnitDefinition): Boolean =
            definition.production?.exitProfile == FactoryExitProfile.NATIVE_SEA ||
                (definition.building != null && definition.foundationMovementType == MovementType.WATER)
    }
}

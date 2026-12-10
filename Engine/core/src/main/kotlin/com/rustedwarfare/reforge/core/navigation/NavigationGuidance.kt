package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.tactics.approach

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Dual-adapter global navigation guidance seam (ADR-012 / ENG-P016-008 / ENG-P016-009D).
 *
 * Unifies:
 * - [ChunkedFlowFieldAdapter]: O(1) direct-drive shared Eikonal flow field with 2x2 bilinear smooth
 *   negative gradients, 1-tile narrow-gate centerline axis alignment, mixed-group wide-corridor yield
 *   surcharge, obstructed low-speed gate-queue congestion feedback (counted once per queue segment;
 *   smooth free-flowing exit traffic pays zero surcharge), P1 shadow double-buffer pure monotonic
 *   rebuilds with atomic swap (zero cost-rise backfeed cycles), single nearest-reachable connected
 *   boundary seeding for sealed/fog-blocked targets, and zero-allocation copy-on-write rollback.
 * - [WaypointRouteAdapter]: direct/A* polyline & rectangular `HullRoute` guidance for small squads,
 *   rectangular naval hulls, and fallback when a flow field is unavailable.
 */
internal interface NavigationGuidance {
    data class Sample(
        val aimPosition: Position,
        val dirX: Double,
        val dirY: Double,
        val remainingDistance: Double,
        val corridorClearanceWorld: Double,
        val finalApproach: Boolean,
        val fromFlowField: Boolean,
        val waypointIndex: Int = 0,
    )

    fun sampleGuidance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        fallbackAim: Position,
        finalPoint: Boolean,
        executionStep: Long = 0L,
    ): Sample

    /**
     * O(1) geodesic distance estimate from [at] to [goal] for [unit] on [terrain].
     * Uses the live flow-field Eikonal potential when available; falls back to Euclidean distance.
     */
    fun sampleGeodesicDistance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        at: Position,
        goal: Position,
    ): Double = hypot(goal.x - at.x, goal.y - at.y)

    /**
     * O(1) unit-length flow-field travel direction `(dirX, dirY)` at [unit]'s position when a live
     * flow field exists for [unit]; returns null when falling back to direct/waypoint guidance.
     */
    fun sampleFlowDirection(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        goal: Position,
    ): Pair<Double, Double>? = null
}

/**
 * Continuous line-of-sight waypoint/polyline & rectangular [HullRoute] guidance adapter
 * (ADR-012 / ADR-016 / ENG-P017-004).
 *
 * Drives individual units, small squads (`< 4`), claimed final landing approaches, and rectangular
 * naval hulls without 20px breadcrumbs:
 * - Accumulates exact remaining polyline distance across `unit.pathPoints`;
 * - Aims continuously along the active LOS-clear leg and seamlessly rejoins downstream LOS-clear
 *   waypoints whenever the immediate front waypoint is occluded after a lateral push.
 */
internal object WaypointRouteAdapter : NavigationGuidance {
    override fun sampleGuidance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        fallbackAim: Position,
        finalPoint: Boolean,
        executionStep: Long,
    ): NavigationGuidance.Sample {
        val points = unit.pathPoints
        val mapW = terrain.widthTiles.toDouble() * terrain.tileWidth
        val mapH = terrain.heightTiles.toDouble() * terrain.tileHeight
        val queryPos = if (unit.nativeTransportPlacement) {
            Position(unit.position.x.coerceIn(0.0, mapW), unit.position.y.coerceIn(0.0, mapH))
        } else {
            unit.position
        }
        val movement = UnitLocomotion.movement(unit)
        val nonInPlaceTurn = !movement.canTurnInPlace

        var chosenIndex = 0
        var chosenAim = points.firstOrNull() ?: fallbackAim
        if (points.size >= 2) {
            val hull = HullRoute.forUnit(
                unit = unit,
                maneuver = unit.followsManeuverRoute,
                tileWidth = terrain.tileWidth,
                tileHeight = terrain.tileHeight,
            )
            val routeR = host.routeRadius(unit)
            val clearR = UnitLocomotion.terrainPassabilityRadius(unit, terrain.tileWidth, terrain.tileHeight)
            val occupancy = host.routeOccupancy(unit)
            if (nonInPlaceTurn) {
                val rMin = UnitLocomotion.minimumTurnRadius(movement.moveSpeed, movement.maxTurnSpeed)
                val paddedR = clearR + 1.4
                val wideTangentR = max(clearR + 4.5, clearR * 1.45)
                val travelHeading = if (unit.reversing) {
                    com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane.normalize(unit.heading + 180.0)
                } else unit.heading
                val travelRad = Math.toRadians(travelHeading)
                // ScreenPlane: 0 deg = (0, -1), 90 deg = (+1, 0), so starboard right-normal is (cos, sin)
                val rx = cos(travelRad)
                val ry = sin(travelRad)
                val cRightX = queryPos.x + rx * rMin
                val cRightY = queryPos.y + ry * rMin
                val cLeftX = queryPos.x - rx * rMin
                val cLeftY = queryPos.y - ry * rMin

                var idx = 0
                // If an initial wide turning arc carried the unit into open water/land with a forward-aligned
                // wide-clearance tangent straight to a downstream leg, join it instead of diving back into an inner bank.
                for (i in points.lastIndex downTo 1) {
                    val cand = points[i]
                    val candHeading = com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane.desired(queryPos, cand)
                    if (abs(com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane.difference(candHeading, travelHeading)) <= 50.0 &&
                        PlanningSegmentClearance.allows(terrain, queryPos, cand, max(routeR, wideTangentR), wideTangentR) &&
                        host.continuationFits(terrain, queryPos, cand, unit.heading, hull, routeR, occupancy)
                    ) {
                        idx = i
                        break
                    }
                }
                while (idx < points.lastIndex) {
                    val w0 = points[idx]
                    val w1 = points[idx + 1]
                    val nextClear = PlanningSegmentClearance.allows(terrain, queryPos, w1, routeR, paddedR) &&
                        host.continuationFits(terrain, queryPos, w1, unit.heading, hull, routeR, occupancy)
                    if (!nextClear) break
                    val curClear = PlanningSegmentClearance.allows(terrain, queryPos, w0, routeR, clearR) &&
                        host.continuationFits(terrain, queryPos, w0, unit.heading, hull, routeR, occupancy)
                    val segDx = w1.x - w0.x
                    val segDy = w1.y - w0.y
                    val segLen = hypot(segDx, segDy)
                    val passedTurnPlane = if (segLen > 1e-4) {
                        val along = ((queryPos.x - w0.x) * segDx + (queryPos.y - w0.y) * segDy) / segLen
                        val lateral = abs((queryPos.x - w0.x) * segDy - (queryPos.y - w0.y) * segDx) / segLen
                        along >= -min(10.0, rMin * 0.20) && lateral <= max(rMin * 1.35, 36.0)
                    } else true
                    val insideMinTurnCircle = rMin > 4.0 && (
                        hypot(w0.x - cRightX, w0.y - cRightY) < rMin - 2.0 ||
                            hypot(w0.x - cLeftX, w0.y - cLeftY) < rMin - 2.0
                        )
                    if (!curClear || passedTurnPlane || insideMinTurnCircle) {
                        idx++
                    } else {
                        break
                    }
                }
                if (idx == 0 && !(PlanningSegmentClearance.allows(terrain, queryPos, points[0], routeR, clearR) &&
                        host.continuationFits(terrain, queryPos, points[0], unit.heading, hull, routeR, occupancy))
                ) {
                    for (i in points.lastIndex downTo 1) {
                        val cand = points[i]
                        if (PlanningSegmentClearance.allows(terrain, queryPos, cand, routeR, paddedR) &&
                            host.continuationFits(terrain, queryPos, cand, unit.heading, hull, routeR, occupancy)
                        ) {
                            idx = i
                            break
                        }
                    }
                }
                chosenIndex = idx
                chosenAim = points[idx]
            } else {
                val firstClear = host.continuationFits(terrain, queryPos, points[0], unit.heading, hull, routeR, occupancy)
                if (!firstClear) {
                    for (i in points.lastIndex downTo 1) {
                        val cand = points[i]
                        if (host.continuationFits(terrain, queryPos, cand, unit.heading, hull, routeR, occupancy)) {
                            chosenIndex = i
                            chosenAim = cand
                            break
                        }
                    }
                }
            }
        } else if (points.size == 1 && fallbackAim != points[0]) {
            chosenAim = fallbackAim
        }

        val remaining = if (points.isEmpty() || (points.size == 1 && fallbackAim != points[0])) {
            hypot(chosenAim.x - unit.position.x, chosenAim.y - unit.position.y)
        } else {
            var sum = hypot(points[chosenIndex].x - unit.position.x, points[chosenIndex].y - unit.position.y)
            for (i in chosenIndex until points.lastIndex) {
                sum += hypot(points[i + 1].x - points[i].x, points[i + 1].y - points[i].y)
            }
            sum
        }
        val dx = chosenAim.x - unit.position.x
        val dy = chosenAim.y - unit.position.y
        val dist = hypot(dx, dy)
        val dirX = if (dist > 1e-6) dx / dist else 0.0
        val dirY = if (dist > 1e-6) dy / dist else 0.0
        val col = floor(unit.position.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val row = floor(unit.position.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
        val minTile = min(terrain.tileWidth, terrain.tileHeight).toDouble()
        val isLastLeg = if (points.isEmpty()) finalPoint else (chosenIndex == points.lastIndex)
        val chosenFinal = finalPoint && isLastLeg && remaining <= minTile * 1.5
        val clearRings = terrain.clearanceRings(col, row)
        val clearWorld = if (clearRings <= 0) 0.0 else (clearRings * 2.0 - 1.0) * minTile
        return NavigationGuidance.Sample(
            aimPosition = chosenAim,
            dirX = dirX,
            dirY = dirY,
            remainingDistance = remaining,
            corridorClearanceWorld = clearWorld,
            finalApproach = chosenFinal,
            fromFlowField = false,
            waypointIndex = chosenIndex,
        )
    }
}


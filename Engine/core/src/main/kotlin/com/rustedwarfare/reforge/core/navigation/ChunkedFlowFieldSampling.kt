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


internal fun ChunkedFlowFieldAdapter.sampleGuidanceImpl(
    host: UnitMovementHost,
    unit: MutableUnit,
    terrain: PlanningTerrain,
    fallbackAim: Position,
    finalPoint: Boolean,
    executionStep: Long,
): NavigationGuidance.Sample {
    val lm = unit.landingMember
    if (!host.trafficSeparationEnabled || lm == null || lm.claimed != null) {
        return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint, executionStep)
    }
    if (unit.nav.flowBypassActive && unit.pathPoints.size > 1) {
        return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint, executionStep)
    }
    val formationSlot = lm.group.formationSlotsByUnit[unit.unitId]
    val isFormationSlotMode = formationSlot != null
    if (formationSlot != null) {
        val checkRadius = max(1.0, ChunkedFlowFieldAdapter.flowPassabilityRadius(unit, terrain.tileWidth, terrain.tileHeight))
        if (!FormationChokepointCoordinator.shouldUseSharedThroatFlow(unit, terrain, formationSlot, lm.group.click, checkRadius)) {
            return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint, executionStep)
        }
    }
    val field = fieldForUnit(unit, terrain)
        ?: return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint, executionStep)

    val w = field.width
    val h = field.height
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val minTile = min(tw, th)
    val unitRadius = max(1.0, ChunkedFlowFieldAdapter.flowPassabilityRadius(unit, terrain.tileWidth, terrain.tileHeight))
    val col = floor(unit.position.x / tw).toInt().coerceIn(0, w - 1)
    val row = floor(unit.position.y / th).toInt().coerceIn(0, h - 1)
    var idx = row * w + col
    var cellCost = field.cost[idx]
    var snappedFromShoulder = false
    if (cellCost >= ChunkedFlowFieldAdapter.INF_COST_F) {
        var bestIdx = -1
        var bestCost = ChunkedFlowFieldAdapter.INF_COST_F
        for (ring in 1..3) {
            for (dy in -ring..ring) {
                val nr = row + dy
                if (nr !in 0 until h) continue
                for (dx in -ring..ring) {
                    if (abs(dx) != ring && abs(dy) != ring) continue
                    val nc = col + dx
                    if (nc !in 0 until w) continue
                    val nIdx = nr * w + nc
                    val ncCost = field.cost[nIdx]
                    if (ncCost < bestCost && PlanningSegmentClearance.gridLineUnblocked(terrain, col, row, nc, nr)) {
                        bestCost = ncCost
                        bestIdx = nIdx
                    }
                }
            }
            if (bestIdx >= 0) break
        }
        if (bestIdx < 0) {
            return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint, executionStep)
        }
        idx = bestIdx
        cellCost = bestCost
        snappedFromShoulder = true
    }

    // 2x2 bilinear smooth negative gradient across passable neighbor cell centers
    val cf = terrain.clearanceField()
    val reqR = field.requiredRings
    var vx = 0.0
    var vy = 0.0
    val bilinear = if (snappedFromShoulder) null else sampleBilinearGradient(field, cf, reqR, unit.position.x, unit.position.y)
    if (bilinear != null) {
        vx = bilinear.x
        vy = bilinear.y
    } else if (snappedFromShoulder) {
        // Unit's wide hull was nudged onto a sub-band wall-shoulder tile (rings < requiredRings):
        // blend an inward pull toward the nearest band-valid interior cell center with its downstream
        // flow gradient so heavy units never scrape flat along a gate wall shoulder.
        val vcX = (idx % w + 0.5) * tw - unit.position.x
        val vcY = (idx / w + 0.5) * th - unit.position.y
        val vcLen = hypot(vcX, vcY)
        val fx = field.dirX[idx].toDouble()
        val fy = field.dirY[idx].toDouble()
        val fLen = hypot(fx, fy)
        val pullX = if (vcLen > 1e-4) vcX / vcLen else 0.0
        val pullY = if (vcLen > 1e-4) vcY / vcLen else 0.0
        val flowX = if (fLen > 1e-4) fx / fLen else 0.0
        val flowY = if (fLen > 1e-4) fy / fLen else 0.0
        vx = pullX * 0.65 + flowX * 0.35
        vy = pullY * 0.65 + flowY * 0.35
        val len = hypot(vx, vy)
        if (len > 1e-4) {
            vx /= len; vy /= len
        } else {
            return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint)
        }
    } else {
        vx = field.dirX[idx].toDouble()
        vy = field.dirY[idx].toDouble()
        val len = hypot(vx, vy)
        if (len > 1e-4) {
            vx /= len; vy /= len
        } else {
            val gdx = field.effectiveGoalWorld.x - unit.position.x
            val gdy = field.effectiveGoalWorld.y - unit.position.y
            val gd = hypot(gdx, gdy)
            if (cellCost <= 40f && gd > 1e-4) {
                vx = gdx / gd; vy = gdy / gd
            } else {
                return WaypointRouteAdapter.sampleGuidance(host, unit, terrain, fallbackAim, finalPoint)
            }
        }
    }

    val remainingWorld = (cellCost / ChunkedFlowFieldAdapter.BASE_STEP_COST) * minTile
    val goalDx0 = field.effectiveGoalWorld.x - unit.position.x
    val goalDy0 = field.effectiveGoalWorld.y - unit.position.y
    val goalDist = hypot(goalDx0, goalDy0)
    val terrainHull = UnitLocomotion.terrainHull(unit, terrain)
    val routeR = host.routeRadius(unit)

    // Direct-to-goal shortcut: MUST pass BOTH true hull clearance AND zero toll-gate crossing!
    // Exact Eikonal geodesic lower-bound short-circuit: subtract own-cell congestion/yield surcharge
    // (since `segmentClearAndTollFree` allows exiting the unit's own current cell onto a toll-free chord).
    val modForOwn = flowCostModulator
    val ownModExtra = if (field.anyModulatorTollActive && modForOwn != null) {
        val raw = modForOwn.additionalSlowness(
            ownerPlayerId = field.key.ownerId,
            movementType = field.key.movementType,
            clearanceBand = field.key.clearanceBand,
            col = idx % w,
            row = idx / w,
            baseSlowness = ChunkedFlowFieldAdapter.BASE_STEP_COST,
            congestionPenalty = field.congestionPenalty[idx].toFloat(),
        )
        if (raw.isFinite() && raw > 0f) min(raw, 1_000_000f).toDouble() else 0.0
    } else 0.0
    val ownCellExtraWorld = ((field.congestionPenalty[idx].toDouble() +
        ownModExtra +
        if (field.key.smallYieldsWideCorridor && field.wideYieldMask[idx]) ChunkedFlowFieldAdapter.WIDE_CORRIDOR_YIELD_SURCHARGE.toDouble() else 0.0) /
        ChunkedFlowFieldAdapter.BASE_STEP_COST) * minTile
    val directGoalClear = (remainingWorld - ownCellExtraWorld) <= goalDist * 1.25 + minTile * 3.0 &&
        segmentClearAndTollFree(
            terrain, field, terrainHull, unit.position, field.effectiveGoalWorld, routeR, unitRadius,
            fallbackHeading = unit.heading,
        )
    val safeAim = if (directGoalClear) {
        val gdx = field.effectiveGoalWorld.x - unit.position.x
        val gdy = field.effectiveGoalWorld.y - unit.position.y
        val gd = hypot(gdx, gdy)
        if (gd > 1e-4) {
            vx = gdx / gd; vy = gdy / gd
        }
        field.effectiveGoalWorld
    } else {
        // 1-tile narrow-gate centerline alignment within 1-2 tiles upstream or inside a pinhole
        val pinholeAim = alignSingleTilePinholeAim(field, terrain, unit.position, col, row, unitRadius)
        if (pinholeAim != null) {
            val pdx = pinholeAim.x - unit.position.x
            val pdy = pinholeAim.y - unit.position.y
            val pd = hypot(pdx, pdy)
            if (pd > 1e-4) {
                vx = pdx / pd; vy = pdy / pd
            }
            pinholeAim
        } else {
            // Smooth forward aim along the 2x2 bilinear Eikonal gradient (keeps wide gates transversely uniform
            // and open fields smooth without 8-neighbor cell quantization), verified for full hull clearance
            // (toll-skipping is already blocked on directGoalClear; flow-aligned traffic inside a tolled wide
            // gate retains full bilinear smoothness); falls back to steepest-descent clear cell center near sharp corners.
            val mapW = w * tw
            val mapH = h * th
            val lookDist = min(remainingWorld.coerceAtLeast(minTile * 0.9), minTile * 2.2)
            val gradAim = Position(
                (unit.position.x + vx * lookDist).coerceIn(unitRadius, mapW - unitRadius),
                (unit.position.y + vy * lookDist).coerceIn(unitRadius, mapH - unitRadius),
            )
            if (segmentClearWithHull(terrain, terrainHull, unit.position, gradAim, routeR, unitRadius, unit.heading)) {
                gradAim
            } else {
                val recovered = resolveObstructedFlowAim(
                    field = field,
                    terrain = terrain,
                    terrainHull = terrainHull,
                    pos = unit.position,
                    heading = unit.heading,
                    col = col,
                    row = row,
                    idx = idx,
                    cellCost = cellCost,
                    snappedFromShoulder = snappedFromShoulder,
                    routeR = routeR,
                    unitRadius = unitRadius,
                    fallbackAim = fallbackAim,
                )
                if (recovered.updateDir) {
                    vx = recovered.dirX
                    vy = recovered.dirY
                }
                recovered.aim
            }
        }
    }

    val clearRings = cf.clearanceRings(col, row)
    val clearWorld = if (clearRings <= 0) 0.0 else (clearRings * 2.0 - 1.0) * minTile

    return NavigationGuidance.Sample(
        aimPosition = safeAim,
        dirX = vx,
        dirY = vy,
        remainingDistance = remainingWorld,
        corridorClearanceWorld = clearWorld,
        finalApproach = !isFormationSlotMode && directGoalClear && goalDist <= minTile,
        fromFlowField = true,
    )
}

internal fun ChunkedFlowFieldAdapter.sampleGeodesicDistanceImpl(
    host: UnitMovementHost,
    unit: MutableUnit,
    terrain: PlanningTerrain,
    at: Position,
    goal: Position,
): Double {
    val field = fieldForUnit(unit, terrain) ?: return hypot(goal.x - at.x, goal.y - at.y)
    if (!field.liveValid || field.terrain !== terrain) return hypot(goal.x - at.x, goal.y - at.y)
    val w = field.width
    val h = field.height
    val col = floor(at.x / field.tileWidth).toInt().coerceIn(0, w - 1)
    val row = floor(at.y / field.tileHeight).toInt().coerceIn(0, h - 1)
    val c = field.cost[row * w + col]
    if (c >= ChunkedFlowFieldAdapter.INF_COST_F) return hypot(goal.x - at.x, goal.y - at.y)
    val minTile = min(field.tileWidth, field.tileHeight).toDouble()
    return (c.toDouble() / ChunkedFlowFieldAdapter.BASE_STEP_COST.toDouble()) * minTile
}

internal fun ChunkedFlowFieldAdapter.sampleFlowDirectionImpl(
    host: UnitMovementHost,
    unit: MutableUnit,
    terrain: PlanningTerrain,
    goal: Position,
): Pair<Double, Double>? {
    val field = fieldForUnit(unit, terrain) ?: return null
    if (!field.liveValid || field.terrain !== terrain) return null
    val w = field.width
    val h = field.height
    val col = floor(unit.position.x / field.tileWidth).toInt().coerceIn(0, w - 1)
    val row = floor(unit.position.y / field.tileHeight).toInt().coerceIn(0, h - 1)
    val idx = row * w + col
    val cf = terrain.clearanceField()
    val bilinear = sampleBilinearGradient(field, cf, field.requiredRings, unit.position.x, unit.position.y)
    if (bilinear != null) return bilinear.x to bilinear.y
    val fx = field.dirX[idx].toDouble()
    val fy = field.dirY[idx].toDouble()
    val mag = hypot(fx, fy)
    return if (mag > 1e-4) (fx / mag) to (fy / mag) else null
}

/**
 * 2x2 bilinear interpolation of cell-center negative Eikonal gradients over passable cells only.
 * Blocked or out-of-band cells carry weight 0 so gradients never pull units into rock corners.
 */
internal fun ChunkedFlowFieldAdapter.sampleBilinearGradient(
    field: ChunkedField,
    cf: TerrainClearanceField,
    reqRings: Int,
    wx: Double,
    wy: Double,
): Position? {
    val w = field.width
    val h = field.height
    val gx = wx / field.tileWidth.toDouble() - 0.5
    val gy = wy / field.tileHeight.toDouble() - 0.5
    val c0 = floor(gx).toInt()
    val r0 = floor(gy).toInt()
    val fx = (gx - c0).coerceIn(0.0, 1.0)
    val fy = (gy - r0).coerceIn(0.0, 1.0)

    var sx = 0.0
    var sy = 0.0
    var wSum = 0.0
    for (dr in 0..1) {
        val r = r0 + dr
        if (r !in 0 until h) continue
        val wy0 = if (dr == 0) 1.0 - fy else fy
        val base = r * w
        for (dc in 0..1) {
            val c = c0 + dc
            if (c !in 0 until w) continue
            val nIdx = base + c
            if (cf.clearanceRingsAt(nIdx) < reqRings || field.cost[nIdx] >= ChunkedFlowFieldAdapter.INF_COST_F) continue
            val dx = field.dirX[nIdx].toDouble()
            val dy = field.dirY[nIdx].toDouble()
            if (dx == 0.0 && dy == 0.0) continue
            val wt = (if (dc == 0) 1.0 - fx else fx) * wy0
            if (wt > 0.0) {
                sx += dx * wt
                sy += dy * wt
                wSum += wt
            }
        }
    }
    if (wSum <= 1e-6) return null
    val mag = hypot(sx, sy)
    // Guard against watershed ridges where opposing neighbor cells point toward different gates
    // and cancel each other out (`mag / wSum < 0.45`): fall back to nearest cell's non-canceling gradient.
    if (mag <= 0.45 * wSum) return null
    return Position(sx / mag, sy / mag)
}

/**
 * 1-tile narrow-gate centerline axis alignment:
 * When the unit's current cell or its 1..2 downstream steepest-descent cells pass through a 1-tile
 * pinhole (`reqRings == 1`), smoothly aligns the unit onto the gate centerline axis before/through
 * the jambs so circular hulls never clip corners or arch across the entrance.
 */
internal fun ChunkedFlowFieldAdapter.alignSingleTilePinholeAim(
    field: ChunkedField,
    terrain: PlanningTerrain,
    pos: Position,
    startCol: Int,
    startRow: Int,
    unitRadius: Double,
): Position? {
    if (field.requiredRings > 1) return null
    val w = field.width
    val h = field.height
    val cf = terrain.clearanceField()
    // A 1-tile pinhole always has clearanceRings == 1; 2 orthogonal steps reduce clearanceRings by at most 2,
    // so any open-space cell with clearanceRings > 3 is mathematically guaranteed to have no pinhole within 2 hops.
    if (cf.clearanceRingsAt(startRow * w + startCol) > 3) return null
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()

    // Walk up to 2 orthogonal steepest-descent steps to detect an imminent or current 1-tile pinhole.
    var curC = startCol
    var curR = startRow
    var pinC = -1
    var pinR = -1
    var pinAxis = 0 // 1 = horizontal passage (walls up/down), 2 = vertical passage (walls left/right)
    var pinDir = 0  // +1 or -1 along passage axis

    for (step in 0..2) {
        val axis = ChunkedFlowFieldAdapter.singleTilePinholeAxis(terrain, curC, curR)
        if (axis != 0) {
            pinC = curC
            pinR = curR
            pinAxis = axis
            // Determine travel sign along the pinhole axis from potential drop
            pinDir = if (axis == 1) {
                val leftC = if (curC > 0) field.cost[curR * w + curC - 1] else ChunkedFlowFieldAdapter.INF_COST_F
                val rightC = if (curC + 1 < w) field.cost[curR * w + curC + 1] else ChunkedFlowFieldAdapter.INF_COST_F
                if (rightC <= leftC) +1 else -1
            } else {
                val upC = if (curR > 0) field.cost[(curR - 1) * w + curC] else ChunkedFlowFieldAdapter.INF_COST_F
                val downC = if (curR + 1 < h) field.cost[(curR + 1) * w + curC] else ChunkedFlowFieldAdapter.INF_COST_F
                if (downC <= upC) +1 else -1
            }
            break
        }
        // Advance 1 step to steepest lower-cost orthogonal neighbor
        val curCost = field.cost[curR * w + curC]
        var nextC = -1
        var nextR = -1
        var bestCost = curCost
        for (d in 0 until 4) {
            val nc = curC + ChunkedFlowFieldAdapter.ORTHO_DX[d]
            val nr = curR + ChunkedFlowFieldAdapter.ORTHO_DY[d]
            if (nc !in 0 until w || nr !in 0 until h) continue
            val nIdx = nr * w + nc
            if (cf.clearanceRingsAt(nIdx) < 1) continue
            val c = field.cost[nIdx]
            if (c < bestCost) {
                bestCost = c
                nextC = nc
                nextR = nr
            }
        }
        if (nextC < 0) break
        curC = nextC
        curR = nextR
    }
    if (pinAxis == 0) return null

    val latSlack = max(1.5, min(tw, th) * 0.5 - unitRadius - 1.25)
    val funnelBand = min(tw, th) * 0.36
    if (pinAxis == 1) {
        // Horizontal 1-tile gate (walls above/below): centerline is Y = (pinR + 0.5) * th
        val axisY = (pinR + 0.5) * th
        val gateEntryX = if (pinDir > 0) pinC * tw else (pinC + 1) * tw
        val distBeforeEntry = (gateEntryX - pos.x) * pinDir
        val latErr = abs(pos.y - axisY)
        return when {
            // Pressing against the jamb cheek right beside the opening: slide purely tangentially onto centerline!
            distBeforeEntry in -2.0..(unitRadius + 5.0) && latErr > latSlack -> {
                val safeX = (gateEntryX - pinDir * (unitRadius + 3.5)).coerceIn(unitRadius, w * tw - unitRadius)
                Position(safeX, axisY)
            }
            // Well off-axis upstream: curve smoothly toward an approach point ahead of the opening without
            // forcing two cars onto the same dead-stop dot right in front of the jamb.
            distBeforeEntry > unitRadius + 5.0 && latErr > funnelBand -> {
                val leadX = (gateEntryX - pinDir * max(tw * 0.65, min(distBeforeEntry * 0.45, tw * 1.1)))
                    .coerceIn(unitRadius, w * tw - unitRadius)
                Position(leadX, axisY)
            }
            else -> {
                // Within funnel band or already inside pinhole: drive straight along centerline through exit!
                var exitC = pinC
                while (exitC + pinDir in 0 until w && ChunkedFlowFieldAdapter.singleTilePinholeAxis(terrain, exitC + pinDir, pinR) == 1) {
                    exitC += pinDir
                }
                val aimX = ((exitC + 0.5 + pinDir * 1.15) * tw).coerceIn(unitRadius, w * tw - unitRadius)
                Position(aimX, axisY)
            }
        }
    } else {
        // Vertical 1-tile gate (walls left/right): centerline is X = (pinC + 0.5) * tw
        val axisX = (pinC + 0.5) * tw
        val gateEntryY = if (pinDir > 0) pinR * th else (pinR + 1) * th
        val distBeforeEntry = (gateEntryY - pos.y) * pinDir
        val latErr = abs(pos.x - axisX)
        return when {
            distBeforeEntry in -2.0..(unitRadius + 5.0) && latErr > latSlack -> {
                val safeY = (gateEntryY - pinDir * (unitRadius + 3.5)).coerceIn(unitRadius, h * th - unitRadius)
                Position(axisX, safeY)
            }
            distBeforeEntry > unitRadius + 5.0 && latErr > funnelBand -> {
                val leadY = (gateEntryY - pinDir * max(th * 0.65, min(distBeforeEntry * 0.45, th * 1.1)))
                    .coerceIn(unitRadius, h * th - unitRadius)
                Position(axisX, leadY)
            }
            else -> {
                var exitR = pinR
                while (exitR + pinDir in 0 until h && ChunkedFlowFieldAdapter.singleTilePinholeAxis(terrain, pinC, exitR + pinDir) == 2) {
                    exitR += pinDir
                }
                val aimY = ((exitR + 0.5 + pinDir * 1.15) * th).coerceIn(unitRadius, h * th - unitRadius)
                Position(axisX, aimY)
            }
        }
    }
}

private data class RecoveredFlowAim(
    val aim: Position,
    val dirX: Double = 0.0,
    val dirY: Double = 0.0,
    val updateDir: Boolean = false,
)

@Suppress("LongParameterList")
private fun ChunkedFlowFieldAdapter.resolveObstructedFlowAim(
    field: ChunkedField,
    terrain: PlanningTerrain,
    terrainHull: MovementCollisionShape?,
    pos: Position,
    heading: Double,
    col: Int,
    row: Int,
    idx: Int,
    cellCost: Float,
    snappedFromShoulder: Boolean,
    routeR: Double,
    unitRadius: Double,
    fallbackAim: Position,
): RecoveredFlowAim {
    val w = field.width
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val ownCenter = Position((idx % w + 0.5) * tw, (idx / w + 0.5) * th)
    fun directed(target: Position): RecoveredFlowAim {
        val dx = target.x - pos.x
        val dy = target.y - pos.y
        val len = hypot(dx, dy)
        return if (len > 1e-4) RecoveredFlowAim(target, dx / len, dy / len, updateDir = true)
        else RecoveredFlowAim(target)
    }
    if (snappedFromShoulder) return directed(ownCenter)
    val descentAim = walkSteepestDescentAim(field, terrain, terrainHull, pos, idx, cellCost, routeR, unitRadius, heading)
    if (descentAim != null) return directed(descentAim)
    val od = hypot(ownCenter.x - pos.x, ownCenter.y - pos.y)
    if (od > 1.5 && segmentClearWithHull(terrain, terrainHull, pos, ownCenter, routeR, unitRadius, heading)) {
        return directed(ownCenter)
    }
    val inlandAim = findInlandCoastalRecoveryAim(field, terrain, terrainHull, pos, col, row, routeR, unitRadius, heading)
    if (inlandAim != null) return directed(inlandAim)
    if (segmentClearWithHull(terrain, terrainHull, pos, fallbackAim, routeR, unitRadius, heading)) {
        return RecoveredFlowAim(fallbackAim)
    }
    return RecoveredFlowAim(ownCenter)
}

internal fun ChunkedFlowFieldAdapter.walkSteepestDescentAim(
    field: ChunkedField,
    terrain: PlanningTerrain,
    terrainHull: MovementCollisionShape?,
    pos: Position,
    startIdx: Int,
    startCost: Float,
    routeR: Double,
    unitRadius: Double,
    fallbackHeading: Double = 0.0,
): Position? {
    val w = field.width
    val h = field.height
    val cf = terrain.clearanceField()
    val reqR = field.requiredRings
    var curC = startIdx % w
    var curR = startIdx / w
    var curCost = startCost
    var bestClear: Position? = null
    for (hop in 0 until 4) {
        var nextC = -1
        var nextR = -1
        var nextCost = curCost
        for (d in 0 until 8) {
            val nc = curC + ChunkedFlowFieldAdapter.DX[d]
            val nr = curR + ChunkedFlowFieldAdapter.DY[d]
            if (nc !in 0 until w || nr !in 0 until h) continue
            val nIdx = nr * w + nc
            if (cf.clearanceRingsAt(nIdx) < reqR) continue
            if (d >= 4 && (cf.clearanceRingsAt(curR * w + nc) < reqR ||
                    cf.clearanceRingsAt(nr * w + curC) < reqR)
            ) continue
            val c = field.cost[nIdx]
            if (c < nextCost) {
                nextCost = c
                nextC = nc
                nextR = nr
            }
        }
        if (nextC < 0) break
        curC = nextC
        curR = nextR
        curCost = nextCost
        val center = Position((curC + 0.5) * terrain.tileWidth, (curR + 0.5) * terrain.tileHeight)
        val clear = segmentClearWithHull(terrain, terrainHull, pos, center, routeR, unitRadius, fallbackHeading)
        if (clear) {
            bestClear = center
        } else if (bestClear != null) {
            break
        }
        if (ChunkedFlowFieldAdapter.singleTilePinholeAxis(terrain, curC, curR) != 0 && clear) break
    }
    return bestClear
}

/**
 * Finds an inland, higher-clearance recovery cell center when a shoreline-hugging unit's forward
 * gradient and steepest-descent probes are all clipped by the coast, preventing suicidal fallback
 * to a water-crossing straight-line [fallbackAim].
 */
internal fun ChunkedFlowFieldAdapter.findInlandCoastalRecoveryAim(
    field: ChunkedField,
    terrain: PlanningTerrain,
    terrainHull: MovementCollisionShape?,
    pos: Position,
    col: Int,
    row: Int,
    routeR: Double,
    unitRadius: Double,
    fallbackHeading: Double,
): Position? {
    val w = field.width
    val h = field.height
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val cf = terrain.clearanceField()
    val reqR = field.requiredRings
    val curRings = cf.clearanceRings(col, row)
    var bestClearAim: Position? = null
    var bestClearRings = -1
    var bestClearCost = Float.POSITIVE_INFINITY
    var bestClearDistSq = Double.POSITIVE_INFINITY
    var bestUnblockedAim: Position? = null
    var bestUnblockedRings = -1
    var bestUnblockedCost = Float.POSITIVE_INFINITY
    var bestUnblockedDistSq = Double.POSITIVE_INFINITY

    for (ring in 1..3) {
        for (dy in -ring..ring) {
            val nr = row + dy
            if (nr !in 0 until h) continue
            for (dx in -ring..ring) {
                if (abs(dx) != ring && abs(dy) != ring) continue
                val nc = col + dx
                if (nc !in 0 until w) continue
                val nIdx = nr * w + nc
                val nRings = cf.clearanceRingsAt(nIdx)
                if (nRings < reqR && nRings <= curRings) continue
                val nCost = field.cost[nIdx]
                if (nCost >= ChunkedFlowFieldAdapter.INF_COST_F) continue
                if (!PlanningSegmentClearance.gridLineUnblocked(terrain, col, row, nc, nr)) continue
                val center = Position((nc + 0.5) * tw, (nr + 0.5) * th)
                val dSq = ScreenPlane.distanceSquared(pos, center)
                if (dSq <= 1.0) continue
                val betterIfClear = bestClearAim == null ||
                    (nRings >= reqR && bestClearRings < reqR) ||
                    (nRings >= reqR && bestClearRings >= reqR && (nCost < bestClearCost - 1e-3f || (abs(nCost - bestClearCost) <= 1e-3f && dSq < bestClearDistSq))) ||
                    (nRings < reqR && bestClearRings < reqR && (nRings > bestClearRings || (nRings == bestClearRings && nCost < bestClearCost)))
                // A blocked fallback matters only until the first passable cell in this ring.
                if (!betterIfClear) continue
                val hullClear = segmentClearWithHull(terrain, terrainHull, pos, center, routeR, unitRadius, fallbackHeading)
                if (hullClear) {
                    bestClearAim = center
                    bestClearRings = nRings
                    bestClearCost = nCost
                    bestClearDistSq = dSq
                } else if (bestClearAim == null) {
                    val better = bestUnblockedAim == null ||
                        nRings > bestUnblockedRings ||
                        (nRings == bestUnblockedRings && (nCost < bestUnblockedCost - 1e-3f || (abs(nCost - bestUnblockedCost) <= 1e-3f && dSq < bestUnblockedDistSq)))
                    if (better) {
                        bestUnblockedAim = center
                        bestUnblockedRings = nRings
                        bestUnblockedCost = nCost
                        bestUnblockedDistSq = dSq
                    }
                }
            }
        }
        if (bestClearAim != null) return bestClearAim
    }
    return bestUnblockedAim
}

internal fun ChunkedFlowFieldAdapter.segmentClearWithHull(
    terrain: PlanningTerrain,
    terrainHull: MovementCollisionShape?,
    from: Position,
    to: Position,
    routeR: Double,
    terrainR: Double,
    fallbackHeading: Double = 0.0,
): Boolean {
    val segmentHeading = if (terrainHull is MovementCollisionShape.Rectangle && ScreenPlane.distanceSquared(from, to) > 1e-8) {
        ScreenPlane.desired(from, to)
    } else {
        fallbackHeading
    }
    val effectiveTerrainR = when (terrainHull) {
        is MovementCollisionShape.Rectangle -> min(terrainR, terrainHull.capRadius)
        else -> terrainR
    }
    return PlanningSegmentClearance.allowsHull(
        terrain = terrain,
        hullGrid = null,
        terrainHull = terrainHull,
        from = from,
        to = to,
        heading = segmentHeading,
        boundaryRadius = routeR,
        terrainRadius = effectiveTerrainR,
    )
}

/**
 * Verifies both true hull-width terrain clearance AND that the chord does not evade toll-gated
 * cells (active congestion penalty or mixed wide-corridor yield cells).
 */
internal fun ChunkedFlowFieldAdapter.segmentClearAndTollFree(
    terrain: PlanningTerrain,
    field: ChunkedField,
    terrainHull: MovementCollisionShape?,
    from: Position,
    to: Position,
    routeR: Double,
    terrainR: Double,
    allowOwnCellToll: Boolean = false,
    fallbackHeading: Double = 0.0,
): Boolean {
    if (!segmentClearWithHull(terrain, terrainHull, from, to, routeR, terrainR, fallbackHeading)) return false
    val mod = flowCostModulator
    val checkModToll = field.anyModulatorTollActive && mod != null
    val checkToll = field.anyCongestionActive || field.key.smallYieldsWideCorridor || checkModToll
    if (!checkToll) return true

    val w = field.width
    val h = field.height
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val dx = to.x - from.x
    val dy = to.y - from.y
    val dist = hypot(dx, dy)
    val stepLen = min(tw, th) * 0.45
    val steps = ceil(dist / stepLen).toInt().coerceAtLeast(1)
    val startCol = floor(from.x / tw).toInt().coerceIn(0, w - 1)
    val startRow = floor(from.y / th).toInt().coerceIn(0, h - 1)
    val startIdx = startRow * w + startCol
    val checkYield = field.key.smallYieldsWideCorridor
    for (i in 1..steps) {
        val t = i.toDouble() / steps.toDouble()
        val c = floor((from.x + dx * t) / tw).toInt().coerceIn(0, w - 1)
        val r = floor((from.y + dy * t) / th).toInt().coerceIn(0, h - 1)
        val idx = r * w + c
        if (allowOwnCellToll && idx == startIdx) continue
        if (field.congestionPenalty[idx] > 0) return false
        if (checkYield && field.wideYieldMask[idx]) return false
        if (checkModToll) {
            val extra = mod.additionalSlowness(
                ownerPlayerId = field.key.ownerId,
                movementType = field.key.movementType,
                clearanceBand = field.key.clearanceBand,
                col = c,
                row = r,
                baseSlowness = ChunkedFlowFieldAdapter.BASE_STEP_COST,
                congestionPenalty = field.congestionPenalty[idx].toFloat(),
            )
            if (extra.isFinite() && extra > 0f) return false
        }
    }
    return true
}


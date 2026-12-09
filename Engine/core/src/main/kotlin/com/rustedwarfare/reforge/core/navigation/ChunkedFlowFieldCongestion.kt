package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.approach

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
 * Obstructed low-speed gate-queue congestion feedback:
 * - Counts ONLY vehicles in or upstream-approaching a constricted gate throat whose forward progress
 *   along the flow field is below `ChunkedFlowFieldAdapter.FREE_FLOW_SPEED_FRACTION * moveSpeed` (smooth free-flowing
 *   traffic exiting a gate pays ZERO penalty).
 * - Credits each obstructed vehicle to at most ONE gate throat cell (walking at most 4 tiles
 *   downstream along `(dirX, dirY)`), stopping immediately at any blocked wall tile so each
 *   queue segment is counted ONCE and never double-counted or attributed across walls.
 * - Triggers a pure monotonic shadow double-buffer rebuild with cut-cost invariance so live
 *   gradients stay tear-free and loop-free.
 */
internal fun ChunkedFlowFieldAdapter.updateObstructedQueueCongestion(
    spatialIndex: WorldSpatialIndex,
    maxShadowRebuilds: Int,
): Pair<Int, Boolean> {
    if (maxShadowRebuilds <= 0) return 0 to true
    var startedShadowRebuilds = 0
    val soa = if (spatialIndex.frozenValid) spatialIndex.soaSnapshot() else null
    val soaCount = soa?.count ?: 0
    val surfaceLayerByte = SpatialLayer.SURFACE.ordinal.toByte()
    for (field in fields.values) {
        if (field.activeSubscribers <= 0 || !field.liveValid || field.shadowActive) continue
        if (startedShadowRebuilds >= maxShadowRebuilds) {
            return startedShadowRebuilds to true
        }
        val w = field.width
        val h = field.height
        val tw = field.tileWidth.toDouble()
        val th = field.tileHeight.toDouble()
        val throatMask = field.gateThroatMask
        var obstructedByCell: HashMap<Int, Int>? = null

        if (soa != null) {
            val layerArr = soa.layer
            val owners = soa.ownerPlayerIds
            val posX = soa.posX
            val posY = soa.posY
            val flightVelX = soa.flightVelX
            val flightVelY = soa.flightVelY
            val headings = soa.heading
            val speeds = soa.speed
            val moveSpeeds = soa.moveSpeed
            val targetOwner = field.key.ownerId
            for (slot in 0 until soaCount) {
                if (layerArr[slot] != surfaceLayerByte) continue
                if (owners[slot] != targetOwner) continue
                if (!soa.hasMoveOrder(slot)) continue
                val col = floor(posX[slot] / tw).toInt()
                val row = floor(posY[slot] / th).toInt()
                if (col !in 0 until w || row !in 0 until h) continue
                val idx = row * w + col
                if (field.cost[idx] >= ChunkedFlowFieldAdapter.INF_COST_F) continue

                val fx = field.dirX[idx].toDouble()
                val fy = field.dirY[idx].toDouble()
                val fLen = hypot(fx, fy)
                if (fLen < 1e-4) continue
                val nfx = fx / fLen
                val nfy = fy / fLen

                val vx: Double
                val vy: Double
                if (soa.isSlidingMode(slot)) {
                    vx = flightVelX[slot]
                    vy = flightVelY[slot]
                } else {
                    val rad = Math.toRadians(headings[slot])
                    vx = sin(rad) * speeds[slot]
                    vy = -cos(rad) * speeds[slot]
                }
                val fwdSpeed = vx * nfx + vy * nfy
                val speedMag = hypot(vx, vy)
                val freeFlowThreshold = ChunkedFlowFieldAdapter.FREE_FLOW_SPEED_FRACTION * max(0.2, moveSpeeds[slot])

                // Smooth free-flowing vehicles making >= 55% forward progress along flow pay ZERO congestion toll.
                if (fwdSpeed >= freeFlowThreshold) continue
                // Fast-moving vehicles already moving away from the flow direction do not represent a forward gate queue.
                if (speedMag >= freeFlowThreshold && (vx * nfx + vy * nfy) / speedMag < -0.25) continue

                // Attribute this obstructed unit to AT MOST ONE gate throat cell (either current cell or
                // the first constricted throat cell within 4 tiles downstream along flow, stopping at walls).
                var targetGateIdx = -1
                if (throatMask[idx]) {
                    targetGateIdx = idx
                } else {
                    for (ahead in 1..4) {
                        val gc = (col + kotlin.math.round(nfx * ahead).toInt()).coerceIn(0, w - 1)
                        val gr = (row + kotlin.math.round(nfy * ahead).toInt()).coerceIn(0, h - 1)
                        if (field.terrain.isBlocked(gc, gr)) break
                        val gIdx = gr * w + gc
                        if (throatMask[gIdx] && field.cost[gIdx] < ChunkedFlowFieldAdapter.INF_COST_F) {
                            targetGateIdx = gIdx
                            break
                        }
                    }
                }
                if (targetGateIdx >= 0) {
                    val weight = if (soa.hardRadius[slot] >= 10.0) 2 else 1
                    val map = obstructedByCell ?: LinkedHashMap<Int, Int>(8).also { obstructedByCell = it }
                    map[targetGateIdx] = (map[targetGateIdx] ?: 0) + weight
                }
            }
        }

        // O(1) zero-allocation early exit when no unit is obstructed in a gate throat and no prior penalty is active.
        if (obstructedByCell == null && !field.anyCongestionActive) continue

        // Collect candidate throat cells: every contiguous slice containing an obstructed cell plus every currently penalized cell.
        val candidateCells = LinkedHashSet<Int>(16)
        for (k in 0 until field.activeCongestionCount) {
            candidateCells.add(field.activeCongestionCells[k])
        }
        val loadMap = obstructedByCell
        if (loadMap != null) {
            for (seedIdx in loadMap.keys) {
                if (!throatMask[seedIdx]) continue
                val sc = seedIdx % w
                val sr = seedIdx / w
                candidateCells.add(seedIdx)
                val vertWall = NavigationTopologyMasks.isVerticallyBoundedThroat(field.terrain, sc, sr)
                if (vertWall) {
                    var y = sr - 1
                    var steps = 0
                    while (y >= 0 && throatMask[y * w + sc] && steps < 8) {
                        candidateCells.add(y * w + sc); y--; steps++
                    }
                    y = sr + 1
                    steps = 0
                    while (y < h && throatMask[y * w + sc] && steps < 8) {
                        candidateCells.add(y * w + sc); y++; steps++
                    }
                } else {
                    var x = sc - 1
                    var steps = 0
                    while (x >= 0 && throatMask[sr * w + x] && steps < 8) {
                        candidateCells.add(sr * w + x); x--; steps++
                    }
                    x = sc + 1
                    steps = 0
                    while (x < w && throatMask[sr * w + x] && steps < 8) {
                        candidateCells.add(sr * w + x); x++; steps++
                    }
                }
            }
        }

        val rb = undo
        val alreadyFullBackedUp = rb == null || backedUpKeys?.contains(field.key) == true
        var deltaCells: IntArray? = null
        var deltaOldPen: ShortArray? = null
        var deltaCount = 0
        val savedActiveCells = if (!alreadyFullBackedUp) field.activeCongestionCells.copyOf(field.activeCongestionCount) else null
        val savedActiveCount = field.activeCongestionCount
        val savedAnyActive = field.anyCongestionActive

        var changedAny = false
        var anyActive = false
        var minChangedCost = ChunkedFlowFieldAdapter.INF_COST_F
        for (i in candidateCells) {
            val oldPen = field.congestionPenalty[i].toInt()
            val targetPen = if (!throatMask[i] || loadMap == null) {
                0
            } else {
                val c = i % w
                val r = i / w
                val base = r * w
                val ownLoad = loadMap[i] ?: 0
                val vertWall = NavigationTopologyMasks.isVerticallyBoundedThroat(field.terrain, c, r)
                var sum = ownLoad
                var widthCnt = 1
                if (vertWall) {
                    var y = r - 1
                    while (y >= 0 && throatMask[y * w + c] && widthCnt < 8) {
                        sum += loadMap[y * w + c] ?: 0; widthCnt++; y--
                    }
                    y = r + 1
                    while (y < h && throatMask[y * w + c] && widthCnt < 8) {
                        sum += loadMap[y * w + c] ?: 0; widthCnt++; y++
                    }
                } else {
                    var x = c - 1
                    while (x >= 0 && throatMask[base + x] && widthCnt < 8) {
                        sum += loadMap[base + x] ?: 0; widthCnt++; x--
                    }
                    x = c + 1
                    while (x < w && throatMask[base + x] && widthCnt < 8) {
                        sum += loadMap[base + x] ?: 0; widthCnt++; x++
                    }
                }
                val sliceW = max(1, widthCnt)
                val densityPerLane = sum.toDouble() / sliceW.toDouble()
                when {
                    // Single-tile pinhole: gently penalize only when genuine multi-unit queue forms
                    sliceW == 1 && sum >= 3 -> min(ChunkedFlowFieldAdapter.MAX_CONGESTION_PENALTY, (sum - 2) * 14)
                    // Multi-tile wide gate or 2-tile narrow gate: scale by obstructed density per lane
                    sliceW >= 2 && (densityPerLane >= 0.75 || ownLoad >= 2) ->
                        min(ChunkedFlowFieldAdapter.MAX_CONGESTION_PENALTY, ((densityPerLane - 0.5) * 42.0).toInt().coerceAtLeast(if (ownLoad >= 2) (ownLoad - 1) * 12 else 0))
                    else -> 0
                }
            }
            val nextPen = when {
                targetPen >= oldPen + ChunkedFlowFieldAdapter.HYSTERESIS_UP_STEP -> min(ChunkedFlowFieldAdapter.MAX_CONGESTION_PENALTY, oldPen + ChunkedFlowFieldAdapter.HYSTERESIS_UP_STEP)
                targetPen > oldPen + ChunkedFlowFieldAdapter.HYSTERESIS_DEADBAND -> targetPen
                targetPen == 0 && oldPen > 0 -> max(0, oldPen - ChunkedFlowFieldAdapter.HYSTERESIS_DOWN_STEP)
                targetPen + ChunkedFlowFieldAdapter.HYSTERESIS_DEADBAND < oldPen -> max(targetPen, oldPen - ChunkedFlowFieldAdapter.HYSTERESIS_DOWN_STEP)
                else -> oldPen
            }
            if (nextPen > 0) anyActive = true
            if (nextPen != oldPen) {
                if (!alreadyFullBackedUp) {
                    var dc = deltaCells
                    var dp = deltaOldPen
                    if (dc == null || dp == null) {
                        dc = IntArray(8); dp = ShortArray(8)
                        deltaCells = dc; deltaOldPen = dp
                    } else if (deltaCount == dc.size) {
                        dc = dc.copyOf(dc.size shl 1); dp = dp.copyOf(dp.size shl 1)
                        deltaCells = dc; deltaOldPen = dp
                    }
                    dc[deltaCount] = i
                    dp[deltaCount] = oldPen.toShort()
                    deltaCount++
                }
                field.congestionPenalty[i] = nextPen.toShort()
                if (nextPen > 0) field.addActiveCongestionCell(i)
                changedAny = true
                val c = field.cost[i]
                if (c < minChangedCost) minChangedCost = c
                val col = i % w
                val row = i / w
                for (d in 0 until 4) {
                    val nc = col + ChunkedFlowFieldAdapter.ORTHO_DX[d]
                    val nr = row + ChunkedFlowFieldAdapter.ORTHO_DY[d]
                    if (nc in 0 until w && nr in 0 until h) {
                        val ncCost = field.cost[nr * w + nc]
                        if (ncCost < minChangedCost) minChangedCost = ncCost
                    }
                }
            }
        }
        // Compact activeCongestionCells so decayed zero-penalty entries are removed cleanly.
        if (field.activeCongestionCount > 0) {
            var kept = 0
            for (k in 0 until field.activeCongestionCount) {
                val cellIdx = field.activeCongestionCells[k]
                if (field.congestionPenalty[cellIdx] > 0) {
                    field.activeCongestionCells[kept++] = cellIdx
                }
            }
            field.activeCongestionCount = kept
        }
        val anyActiveChanged = field.anyCongestionActive != anyActive
        if (anyActiveChanged) {
            field.anyCongestionActive = anyActive
        }
        if ((changedAny || anyActiveChanged) && !alreadyFullBackedUp) {
            val dcFinal = deltaCells?.copyOf(deltaCount)
            val dpFinal = deltaOldPen?.copyOf(deltaCount)
            val savedCells = checkNotNull(savedActiveCells)
            val prevCostRef = field.cost
            val prevDirXRef = field.dirX
            val prevDirYRef = field.dirY
            val prevLiveValid = field.liveValid
            val prevShadowActive = field.shadowActive
            val prevShadowMinCut = field.shadowMinCut
            val prevCompleted = field.completed
            val prevEffGoal = field.effectiveGoalWorld
            val prevGoalFallback = field.goalWasNearestFallback
            val prevChunkDirty = if (changedAny) field.chunkDirty.copyOf() else null
            val prevChunkBuilt = if (changedAny) field.chunkBuilt.copyOf() else null
            checkNotNull(rb).record {
                if (changedAny) {
                    if (field.cost !== prevCostRef) {
                        val tmpC = field.cost; field.cost = field.shadowCost; field.shadowCost = tmpC
                    }
                    if (field.dirX !== prevDirXRef) {
                        val tmpX = field.dirX; field.dirX = field.shadowDirX; field.shadowDirX = tmpX
                    }
                    if (field.dirY !== prevDirYRef) {
                        val tmpY = field.dirY; field.dirY = field.shadowDirY; field.shadowDirY = tmpY
                    }
                    field.liveValid = prevLiveValid
                    field.shadowActive = prevShadowActive
                    field.shadowMinCut = prevShadowMinCut
                    field.completed = prevCompleted
                    field.effectiveGoalWorld = prevEffGoal
                    field.goalWasNearestFallback = prevGoalFallback
                    if (prevChunkDirty != null) {
                        System.arraycopy(prevChunkDirty, 0, field.chunkDirty, 0, prevChunkDirty.size)
                    }
                    if (prevChunkBuilt != null) {
                        System.arraycopy(prevChunkBuilt, 0, field.chunkBuilt, 0, prevChunkBuilt.size)
                    }
                }
                if (dcFinal != null && dpFinal != null) {
                    for (k in dcFinal.indices) field.congestionPenalty[dcFinal[k]] = dpFinal[k]
                }
                if (field.activeCongestionCells.size < savedActiveCount) {
                    field.activeCongestionCells = savedCells.copyOf()
                } else {
                    System.arraycopy(savedCells, 0, field.activeCongestionCells, 0, savedActiveCount)
                }
                field.activeCongestionCount = savedActiveCount
                field.anyCongestionActive = savedAnyActive
            }
        }
        if (changedAny) {
            startShadowMonotonicRebuild(field, minChangedCost, terrainChanged = false)
            startedShadowRebuilds++
        }
    }
    return startedShadowRebuilds to false
}


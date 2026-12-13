package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.immutable

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Bucket layer for the step-authoritative spatial index. */

/**
 * Marks step start and captures the immutable step-start snapshot into reusable primitive buffers,
 * avoiding per-step `HashMap`, `ArrayList`, `FrozenSpatialUnit`, and `Long` boxing allocations.
 */
internal fun WorldSpatialIndex.beginStepImpl(
    captureFrozen: Boolean = true,
    canDisplace: ((MutableUnit) -> Boolean)? = null,
) {
    if (!captureFrozen) {
        invalidateFrozen()
        return
    }
    for (li in 0 until WorldSpatialIndex.LAYER_COUNT) {
        frozenTables[li].reset()
        maxHardRadius[li] = 0.0
        maxBufferRadius[li] = 0.0
        frozenMaxHardRadius[li] = 0.0
        frozenMaxBufferRadius[li] = 0.0
        frozenMovingCount[li] = 0
        frozenConeRefX[li] = 0.0
        frozenConeRefY[li] = 0.0
        frozenConeMinDot[li] = 1.0
        frozenConeSinMax[li] = 0.0
    }
    for (p in 0 until parkedGroupCount) parkedGroupKeys[p] = null
    parkedGroupCount = 0
    if (removedFrozenSlots.isNotEmpty()) removedFrozenSlots.clear()
    val prevCount = frozenCount
    ensureFrozenCapacity(max(16, entries.size))
    val epoch = if (frozenEpoch == Int.MAX_VALUE) {
        for (e in entries.values) e.frozenEpoch = 0
        if (frozenUnitEpoch.isNotEmpty()) frozenUnitEpoch.fill(0)
        1
    } else frozenEpoch + 1
    frozenEpoch = epoch

    val dstSoa = ensureSoa(max(16, entries.size))
    var idx = 0
    for (li in 0 until WorldSpatialIndex.LAYER_COUNT) {
        val dstTable = frozenTables[li]
        val srcBuckets = buckets[li]
        if (srcBuckets.isEmpty()) continue
        var minCx = Int.MAX_VALUE
        var maxCx = Int.MIN_VALUE
        var minCy = Int.MAX_VALUE
        var maxCy = Int.MIN_VALUE
        srcBuckets.forEachEntry { key, _ ->
            val cx = (key shr 32).toInt()
            val cy = key.toInt()
            if (cx < minCx) minCx = cx
            if (cx > maxCx) maxCx = cx
            if (cy < minCy) minCy = cy
            if (cy > maxCy) maxCy = cy
        }
        val spanXL = maxCx.toLong() - minCx.toLong() + 1L
        val spanYL = maxCy.toLong() - minCy.toLong() + 1L
        val useFlat = minCx <= maxCx && spanXL in 1L..256L && spanYL in 1L..256L && spanXL * spanYL <= 16_384L
        if (useFlat) {
            dstTable.beginFlat(minCx, minCy, spanXL.toInt(), spanYL.toInt(), srcBuckets.size)
        }
        val layerByte = li.toByte()
        srcBuckets.forEachEntry { key, liveList ->
            var bucketHead = -1
            var bucketPrev = -1
            for (i in 0 until liveList.size) {
                val u = liveList[i]
                val shape = u.definition.movementCollision
                val hard = shape.boundingRadius
                val buf = u.definition.bufferBoundingRadius
                if (hard > maxHardRadius[li]) maxHardRadius[li] = hard
                if (buf > maxBufferRadius[li]) maxBufferRadius[li] = buf
                if (u.attachment != null || u.definition.building != null) continue
                val hasOrder = u.moveTarget != null
                val movingNow = hasOrder || u.speed != 0.0
                val anchoredNow = computeStepStartAnchored(u, movingNow, hard)
                val displaceableNow = canDisplace?.invoke(u) ?: true
                val mv = UnitLocomotion.movement(u)
                val flightTargetH = u.definition.movement.flight?.targetHeight ?: 0.0
                val hasAtt = u.attachmentOffsets.isNotEmpty()
                val parkedGroup = if (u.landingMember?.parked == true) u.landingMember?.group else null
                if (parkedGroup != null) markGroupHasParked(parkedGroup)
                val fv = u.flightVelocity
                val preVelX: Double
                val preVelY: Double
                val preVelSpeed: Double
                if (mv.slidingMode || fv.x != 0.0 || fv.y != 0.0) {
                    preVelX = fv.x
                    preVelY = fv.y
                    preVelSpeed = kotlin.math.sqrt(preVelX * preVelX + preVelY * preVelY)
                } else if (u.speed != 0.0) {
                    val vRad = Math.toRadians(u.heading)
                    preVelX = kotlin.math.sin(vRad) * u.speed
                    preVelY = -kotlin.math.cos(vRad) * u.speed
                    preVelSpeed = abs(u.speed)
                } else {
                    preVelX = 0.0
                    preVelY = 0.0
                    preVelSpeed = 0.0
                }
                if (idx >= frozenNextInCell.size) ensureFrozenCapacity(idx + 1)
                val pos = u.position
                dstSoa.posX[idx] = pos.x
                dstSoa.posY[idx] = pos.y
                dstSoa.heading[idx] = u.heading
                dstSoa.speed[idx] = u.speed
                dstSoa.flightVelX[idx] = fv.x
                dstSoa.flightVelY[idx] = fv.y
                dstSoa.velX[idx] = preVelX
                dstSoa.velY[idx] = preVelY
                dstSoa.velSpeed[idx] = preVelSpeed
                val desTarget = u.pathPoints.firstOrNull() ?: u.moveTarget
                if (desTarget != null && mv.moveSpeed > 0.0) {
                    val tdx = desTarget.x - pos.x
                    val tdy = desTarget.y - pos.y
                    val tLen = kotlin.math.hypot(tdx, tdy)
                    if (tLen > 1e-6) {
                        val s = mv.moveSpeed / tLen
                        dstSoa.desiredVelX[idx] = tdx * s
                        dstSoa.desiredVelY[idx] = tdy * s
                    } else {
                        dstSoa.desiredVelX[idx] = 0.0
                        dstSoa.desiredVelY[idx] = 0.0
                    }
                } else {
                    dstSoa.desiredVelX[idx] = 0.0
                    dstSoa.desiredVelY[idx] = 0.0
                }
                dstSoa.writeGeometry(idx, shape, u.heading)
                dstSoa.hardRadius[idx] = hard
                dstSoa.bufferRadius[idx] = buf
                val strictWall = forceStrictHardHull || u.definition.strictExteriorWall
                dstSoa.hardCoreScale[idx] = if (strictWall) 1.0 else u.definition.effectiveHardCoreScale
                dstSoa.definitionRadius[idx] = u.definition.radius
                dstSoa.height[idx] = u.height
                dstSoa.flightTargetHeight[idx] = flightTargetH
                dstSoa.writeMass(idx, u.definition.mass)
                dstSoa.moveSpeed[idx] = mv.moveSpeed
                dstSoa.maxTurnSpeed[idx] = mv.maxTurnSpeed
                dstSoa.layer[idx] = layerByte
                val isCap = shape is MovementCollisionShape.Rectangle
                val altEscort = u.nav.motionContract?.traversalMode == TraversalMode.COHORT_ESCORT ||
                    u.landingMember?.group?.traversalMode == TraversalMode.COHORT_ESCORT
                dstSoa.flags[idx] = NavStepSoA.packFlags(
                    moving = movingNow,
                    anchored = anchoredNow,
                    displaceable = displaceableNow,
                    hasMoveOrder = hasOrder,
                    slidingMode = mv.slidingMode,
                    hasAttachments = hasAtt,
                    factoryExitPhasing = u.factoryExitPhasing,
                    nativeTransportPlacement = u.nativeTransportPlacement,
                    isCapsule = isCap,
                    strictExteriorWall = strictWall,
                    circleHardCore = isCap && u.definition.hardCoreCollision is MovementCollisionShape.Circle,
                    altEscortActive = altEscort,
                    canTurnInPlace = mv.canTurnInPlace,
                    phasingCenterInBuilding = u.factoryExitPhasing && u.phasingCenterInBuilding,
                    phasingFriendlyClearance = u.factoryExitPhasing && u.phasingFriendlyClearance,
                )
                dstSoa.unitIds[idx] = u.unitId
                dstSoa.updateKeys[idx] = u.updateKey
                dstSoa.ownerPlayerIds[idx] = u.ownerPlayerId
                dstSoa.teamIds[idx] = teamByPlayerId[u.ownerPlayerId] ?: u.ownerPlayerId
                dstSoa.producerIds[idx] = u.productionOrigin?.producerId
                dstSoa.parkedClusterKeys[idx] = parkedGroup
                dstSoa.activeClusterKeys[idx] = u.landingMember?.group
                dstSoa.collisionShapes[idx] = shape
                dstSoa.positions[idx] = pos
                if (useFlat) {
                    frozenNextInCell[idx] = -1
                    if (bucketHead < 0) bucketHead = idx else frozenNextInCell[bucketPrev] = idx
                    bucketPrev = idx
                } else {
                    dstTable.append(key, idx, frozenNextInCell)
                }
                val entry = entries[u.unitId]
                if (entry != null) {
                    entry.frozenEpoch = epoch
                    entry.frozenIndex = idx
                }
                if (hard > frozenMaxHardRadius[li]) frozenMaxHardRadius[li] = hard
                if (buf > frozenMaxBufferRadius[li]) frozenMaxBufferRadius[li] = buf
                if (movingNow && preVelSpeed > 1e-6) {
                    val hx = preVelX / preVelSpeed
                    val hy = preVelY / preVelSpeed
                    val mc = frozenMovingCount[li]
                    if (mc == 0) {
                        frozenConeRefX[li] = hx
                        frozenConeRefY[li] = hy
                        frozenConeMinDot[li] = 1.0
                    } else {
                        val d = hx * frozenConeRefX[li] + hy * frozenConeRefY[li]
                        if (d < frozenConeMinDot[li]) frozenConeMinDot[li] = d
                    }
                    frozenMovingCount[li] = mc + 1
                }
                idx++
            }
            if (useFlat && bucketHead >= 0) {
                dstTable.setFlatBucketHead((key shr 32).toInt(), key.toInt(), bucketHead)
            }
        }
    }
    val clearEnd = min(prevCount, frozenUnits.size)
    for (stale in idx until clearEnd) {
        frozenUnits[stale] = null
        frozenUnitEpoch[stale] = 0
    }
    if (idx < dstSoa.count) {
        dstSoa.clearTrailingRefs(idx, dstSoa.count)
    }
    dstSoa.count = idx
    for (li in 0 until WorldSpatialIndex.LAYER_COUNT) {
        val md = frozenConeMinDot[li].coerceIn(-1.0, 1.0)
        frozenConeMinDot[li] = md
        frozenConeSinMax[li] = kotlin.math.sqrt(max(0.0, 1.0 - md * md))
    }
    frozenCount = idx
    frozenValid = true
}

/**
 * Incrementally refreshes frozen step-start snapshots for a small batch of units whose order/motion
 * state changed immediately after [beginStep] (e.g., `pendingFlowStart` fast-start in `SimulationContext`),
 * eliminating a full-map second [beginStep] while keeping frozen fields and opposing-cone bounds exact.
 */
internal fun WorldSpatialIndex.refreshFrozenUnitsImpl(
    changedUnits: List<MutableUnit>,
    canDisplace: ((MutableUnit) -> Boolean)? = null,
) {
    if (changedUnits.isEmpty()) return
    if (!frozenValid || changedUnits.size > 64) {
        beginStep(captureFrozen = true, canDisplace = canDisplace)
        return
    }
    val dstSoa = soaSnapshot()
    var coneDirty = false
    for (i in 0 until changedUnits.size) {
        val u = changedUnits[i]
        if (u.attachment != null || u.definition.building != null) continue
        val entry = entries[u.unitId]
        if (entry == null || entry.frozenEpoch != frozenEpoch || entry.frozenIndex !in 0 until frozenCount) {
            beginStep(captureFrozen = true, canDisplace = canDisplace)
            return
        }
        val slot = entry.frozenIndex
        val shape = u.definition.movementCollision
        val hard = shape.boundingRadius
        val buf = u.definition.bufferBoundingRadius
        val hasOrder = u.moveTarget != null
        val movingNow = hasOrder || u.speed != 0.0
        val anchoredNow = computeStepStartAnchored(u, movingNow, hard)
        val displaceableNow = canDisplace?.invoke(u) ?: true
        val mv = UnitLocomotion.movement(u)
        val fv = u.flightVelocity
        val preVelX: Double
        val preVelY: Double
        val preVelSpeed: Double
        if (mv.slidingMode || fv.x != 0.0 || fv.y != 0.0) {
            preVelX = fv.x
            preVelY = fv.y
            preVelSpeed = kotlin.math.sqrt(preVelX * preVelX + preVelY * preVelY)
        } else if (u.speed != 0.0) {
            val vRad = Math.toRadians(u.heading)
            preVelX = kotlin.math.sin(vRad) * u.speed
            preVelY = -kotlin.math.cos(vRad) * u.speed
            preVelSpeed = abs(u.speed)
        } else {
            preVelX = 0.0
            preVelY = 0.0
            preVelSpeed = 0.0
        }
        val wasMovingWithVel = dstSoa.isMoving(slot) && dstSoa.velSpeed[slot] > 1e-6
        val nowMovingWithVel = movingNow && preVelSpeed > 1e-6
        if (wasMovingWithVel != nowMovingWithVel ||
            (nowMovingWithVel && (dstSoa.velX[slot] != preVelX || dstSoa.velY[slot] != preVelY))
        ) {
            coneDirty = true
        }
        val pos = u.position
        dstSoa.posX[slot] = pos.x
        dstSoa.posY[slot] = pos.y
        dstSoa.positions[slot] = pos
        dstSoa.heading[slot] = u.heading
        dstSoa.speed[slot] = u.speed
        dstSoa.flightVelX[slot] = fv.x
        dstSoa.flightVelY[slot] = fv.y
        dstSoa.writeGeometry(slot, shape, u.heading)
        dstSoa.hardRadius[slot] = hard
        dstSoa.bufferRadius[slot] = buf
        val strictWall = forceStrictHardHull || u.definition.strictExteriorWall
        dstSoa.hardCoreScale[slot] = if (strictWall) 1.0 else u.definition.effectiveHardCoreScale
        dstSoa.moveSpeed[slot] = mv.moveSpeed
        dstSoa.maxTurnSpeed[slot] = mv.maxTurnSpeed
        val isCap = shape is MovementCollisionShape.Rectangle
        val altEscort = u.nav.motionContract?.traversalMode == TraversalMode.COHORT_ESCORT ||
            u.landingMember?.group?.traversalMode == TraversalMode.COHORT_ESCORT
        dstSoa.flags[slot] = NavStepSoA.packFlags(
            moving = movingNow,
            anchored = anchoredNow,
            displaceable = displaceableNow,
            hasMoveOrder = hasOrder,
            slidingMode = mv.slidingMode,
            hasAttachments = dstSoa.hasAttachments(slot),
            factoryExitPhasing = u.factoryExitPhasing,
            nativeTransportPlacement = u.nativeTransportPlacement,
            isCapsule = isCap,
            strictExteriorWall = strictWall,
            circleHardCore = isCap && u.definition.hardCoreCollision is MovementCollisionShape.Circle,
            altEscortActive = altEscort,
            canTurnInPlace = mv.canTurnInPlace,
            phasingCenterInBuilding = u.factoryExitPhasing && u.phasingCenterInBuilding,
            phasingFriendlyClearance = u.factoryExitPhasing && u.phasingFriendlyClearance,
        )
        dstSoa.teamIds[slot] = teamByPlayerId[u.ownerPlayerId] ?: u.ownerPlayerId
        dstSoa.producerIds[slot] = u.productionOrigin?.producerId
        val desTarget = u.pathPoints.firstOrNull() ?: u.moveTarget
        if (desTarget != null && mv.moveSpeed > 0.0) {
            val tdx = desTarget.x - pos.x
            val tdy = desTarget.y - pos.y
            val tLen = kotlin.math.hypot(tdx, tdy)
            if (tLen > 1e-6) {
                val s = mv.moveSpeed / tLen
                dstSoa.desiredVelX[slot] = tdx * s
                dstSoa.desiredVelY[slot] = tdy * s
            } else {
                dstSoa.desiredVelX[slot] = 0.0
                dstSoa.desiredVelY[slot] = 0.0
            }
        } else {
            dstSoa.desiredVelX[slot] = 0.0
            dstSoa.desiredVelY[slot] = 0.0
        }
        dstSoa.parkedClusterKeys[slot] = if (u.landingMember?.parked == true) u.landingMember?.group else null
        dstSoa.activeClusterKeys[slot] = u.landingMember?.group
        dstSoa.collisionShapes[slot] = shape
        dstSoa.velX[slot] = preVelX
        dstSoa.velY[slot] = preVelY
        dstSoa.velSpeed[slot] = preVelSpeed
        if (slot < frozenUnitEpoch.size) frozenUnitEpoch[slot] = 0
    }
    if (coneDirty) {
        for (li in 0 until WorldSpatialIndex.LAYER_COUNT) {
            frozenMovingCount[li] = 0
            frozenConeRefX[li] = 0.0
            frozenConeRefY[li] = 0.0
            frozenConeMinDot[li] = 1.0
            frozenConeSinMax[li] = 0.0
        }
        for (k in 0 until frozenCount) {
            val spd = dstSoa.velSpeed[k]
            if (dstSoa.isMoving(k) && spd > 1e-6) {
                val li = dstSoa.layer[k].toInt()
                val hx = dstSoa.velX[k] / spd
                val hy = dstSoa.velY[k] / spd
                val mc = frozenMovingCount[li]
                if (mc == 0) {
                    frozenConeRefX[li] = hx
                    frozenConeRefY[li] = hy
                    frozenConeMinDot[li] = 1.0
                } else {
                    val d = hx * frozenConeRefX[li] + hy * frozenConeRefY[li]
                    if (d < frozenConeMinDot[li]) frozenConeMinDot[li] = d
                }
                frozenMovingCount[li] = mc + 1
            }
        }
        for (li in 0 until WorldSpatialIndex.LAYER_COUNT) {
            val md = frozenConeMinDot[li].coerceIn(-1.0, 1.0)
            frozenConeMinDot[li] = md
            frozenConeSinMax[li] = kotlin.math.sqrt(max(0.0, 1.0 - md * md))
        }
    }
}

/**
 * Exact O(1) S^1 triangle-inequality proof: returns false when NO moving unit on [layer] can
 * possibly have heading cosine `< cosThreshold` against `(desDirX, desDirY)`.
 */
internal fun WorldSpatialIndex.mightHaveOpposingMoverImpl(
    layer: SpatialLayer,
    desDirX: Double,
    desDirY: Double,
    cosThreshold: Double,
): Boolean {
    if (!frozenValid) return true
    val li = layer.ordinal
    if (frozenMovingCount[li] == 0) return false
    val minDot = frozenConeMinDot[li]
    val c = (desDirX * frozenConeRefX[li] + desDirY * frozenConeRefY[li]).coerceIn(-1.0, 1.0)
    // For angles A = arccos(c), B = arccos(minDot) in [0, pi]: A + B >= pi iff c + minDot <= 0,
    // in which case angle pi (cos = -1.0) is reachable inside the cone and cos(A + B) wraps upward!
    if (c + minDot <= 0.0) return true
    val s = kotlin.math.sqrt(max(0.0, 1.0 - c * c))
    val lowerBound = c * minDot - s * frozenConeSinMax[li]
    return lowerBound < cosThreshold + 1e-9
}

internal fun WorldSpatialIndex.computeStepStartAnchored(u: MutableUnit, movingNow: Boolean, hardRadius: Double): Boolean {
    if (!movingNow) return true
    if (u.moveTarget == null && abs(u.speed) <= 0.05) return true
    if (u.constructionWorking) return true
    if (u.spiderBlink != null) return true
    val waitingEntry = u.passageEntry
    if (waitingEntry != null && !waitingEntry.admitted && !waitingEntry.entered && abs(u.speed) < 0.05) {
        val mouth = waitingEntry.passage.mouths[waitingEntry.side]
        val across = if (mouth.horizontal) u.position.y else u.position.x
        val clearBand = max(1.0, hardRadius) * 1.25
        if (across < mouth.low - clearBand || across > mouth.high + clearBand) return true
    }
    return false
}

internal fun WorldSpatialIndex.hasAnyParkedInGroupImpl(group: Any): Boolean {
    if (!frozenValid) return true
    for (i in 0 until parkedGroupCount) {
        if (parkedGroupKeys[i] === group) return true
    }
    return false
}

internal fun WorldSpatialIndex.markGroupHasParkedImpl(group: Any) {
    for (i in 0 until parkedGroupCount) {
        if (parkedGroupKeys[i] === group) return
    }
    if (parkedGroupCount == parkedGroupKeys.size) {
        parkedGroupKeys = parkedGroupKeys.copyOf(parkedGroupKeys.size shl 1)
    }
    parkedGroupKeys[parkedGroupCount++] = group
}

internal fun WorldSpatialIndex.frozenUnitImpl(unitId: String): FrozenSpatialUnit? {
    val slot = navSlotOf(unitId)
    return if (slot >= 0) materializeFrozenUnitAt(slot) else null
}

/** Returns all step-start frozen snapshots in [layer] in deterministic [updateKey] order. */
internal fun WorldSpatialIndex.frozenLayerUnitsImpl(layer: SpatialLayer): List<FrozenSpatialUnit> {
    if (!frozenValid) return emptyList()
    val table = frozenTables[layer.ordinal]
    if (table.isEmpty()) return emptyList()
    val out = ArrayList<FrozenSpatialUnit>()
    table.forEachHead { headIdx ->
        var cur = headIdx
        while (cur >= 0) {
            out.add(materializeFrozenUnitAt(cur))
            cur = frozenNextInCell[cur]
        }
    }
    out.sortWith(WorldSpatialIndex.FROZEN_KEY_COMPARATOR)
    return out
}


package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.MutableUnit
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
    val prevCount = frozenCount
    ensureFrozenCapacity(max(16, entries.size))
    val epoch = if (frozenEpoch == Int.MAX_VALUE) {
        for (e in entries.values) e.frozenEpoch = 0
        1
    } else frozenEpoch + 1
    frozenEpoch = epoch

    var idx = 0
    for (li in 0 until WorldSpatialIndex.LAYER_COUNT) {
        val layerEnum = SpatialLayer.entries[li]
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
        srcBuckets.forEachEntry { key, liveList ->
            var bucketHead = -1
            var bucketPrev = -1
            for (i in 0 until liveList.size) {
                val u = liveList[i]
                val shape = u.definition.movementCollision
                val hard = shape.boundingRadius
                val buf = u.definition.contactBufferCollision.boundingRadius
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
                val preVelX: Double
                val preVelY: Double
                val preVelSpeed: Double
                if (mv.slidingMode || u.flightVelocity.x != 0.0 || u.flightVelocity.y != 0.0) {
                    preVelX = u.flightVelocity.x
                    preVelY = u.flightVelocity.y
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
                val entry = entries[u.unitId]
                val prior = entry?.cachedFrozen
                val snap = if (prior != null) {
                    prior.unitId = u.unitId
                    prior.updateKey = u.updateKey
                    prior.ownerPlayerId = u.ownerPlayerId
                    prior.layer = layerEnum
                    prior.position = u.position
                    prior.heading = u.heading
                    prior.speed = u.speed
                    prior.flightVelocity = u.flightVelocity
                    prior.hardRadius = hard
                    prior.bufferRadius = buf
                    prior.nativeTransportPlacement = u.nativeTransportPlacement
                    prior.moving = movingNow
                    prior.anchored = anchoredNow
                    prior.displaceableInContact = displaceableNow
                    prior.hasMoveOrder = hasOrder
                    prior.collisionShape = shape
                    prior.mass = u.definition.mass
                    prior.moveSpeed = mv.moveSpeed
                    prior.maxTurnSpeed = mv.maxTurnSpeed
                    prior.slidingMode = mv.slidingMode
                    prior.hasAttachments = hasAtt
                    prior.definitionRadius = u.definition.radius
                    prior.height = u.height
                    prior.flightTargetHeight = flightTargetH
                    prior.parkedClusterKey = parkedGroup
                    prior.activeClusterKey = u.landingMember?.group
                    prior.velX = preVelX
                    prior.velY = preVelY
                    prior.velSpeed = preVelSpeed
                    prior.factoryExitPhasing = u.factoryExitPhasing
                    prior.posX = u.position.x
                    prior.posY = u.position.y
                    prior
                } else {
                    FrozenSpatialUnit(
                        unitId = u.unitId,
                        updateKey = u.updateKey,
                        ownerPlayerId = u.ownerPlayerId,
                        layer = layerEnum,
                        position = u.position,
                        heading = u.heading,
                        speed = u.speed,
                        flightVelocity = u.flightVelocity,
                        hardRadius = hard,
                        bufferRadius = buf,
                        nativeTransportPlacement = u.nativeTransportPlacement,
                        moving = movingNow,
                        anchored = anchoredNow,
                        displaceableInContact = displaceableNow,
                        hasMoveOrder = hasOrder,
                        collisionShape = shape,
                        mass = u.definition.mass,
                        moveSpeed = mv.moveSpeed,
                        maxTurnSpeed = mv.maxTurnSpeed,
                        slidingMode = mv.slidingMode,
                        hasAttachments = hasAtt,
                        definitionRadius = u.definition.radius,
                        height = u.height,
                        flightTargetHeight = flightTargetH,
                        parkedClusterKey = parkedGroup,
                        activeClusterKey = u.landingMember?.group,
                        velX = preVelX,
                        velY = preVelY,
                        velSpeed = preVelSpeed,
                        factoryExitPhasing = u.factoryExitPhasing,
                        posX = u.position.x,
                        posY = u.position.y,
                    ).also { if (entry != null) entry.cachedFrozen = it }
                }
                if (idx >= frozenUnits.size) ensureFrozenCapacity(idx + 1)
                frozenUnits[idx] = snap
                if (useFlat) {
                    frozenNextInCell[idx] = -1
                    if (bucketHead < 0) bucketHead = idx else frozenNextInCell[bucketPrev] = idx
                    bucketPrev = idx
                } else {
                    dstTable.append(key, idx, frozenNextInCell)
                }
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
    for (stale in idx until prevCount) {
        frozenUnits[stale] = null
    }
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
    var coneDirty = false
    for (i in 0 until changedUnits.size) {
        val u = changedUnits[i]
        if (u.attachment != null || u.definition.building != null) continue
        val entry = entries[u.unitId]
        if (entry == null || entry.frozenEpoch != frozenEpoch || entry.frozenIndex !in 0 until frozenCount) {
            beginStep(captureFrozen = true, canDisplace = canDisplace)
            return
        }
        val snap = frozenUnits[entry.frozenIndex]
        if (snap == null) {
            beginStep(captureFrozen = true, canDisplace = canDisplace)
            return
        }
        val shape = u.definition.movementCollision
        val hard = shape.boundingRadius
        val buf = u.definition.contactBufferCollision.boundingRadius
        val hasOrder = u.moveTarget != null
        val movingNow = hasOrder || u.speed != 0.0
        val anchoredNow = computeStepStartAnchored(u, movingNow, hard)
        val displaceableNow = canDisplace?.invoke(u) ?: true
        val mv = UnitLocomotion.movement(u)
        val preVelX: Double
        val preVelY: Double
        val preVelSpeed: Double
        if (mv.slidingMode || u.flightVelocity.x != 0.0 || u.flightVelocity.y != 0.0) {
            preVelX = u.flightVelocity.x
            preVelY = u.flightVelocity.y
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
        val wasMovingWithVel = snap.moving && snap.velSpeed > 1e-6
        val nowMovingWithVel = movingNow && preVelSpeed > 1e-6
        if (wasMovingWithVel != nowMovingWithVel ||
            (nowMovingWithVel && (snap.velX != preVelX || snap.velY != preVelY))
        ) {
            coneDirty = true
        }
        snap.position = u.position
        snap.posX = u.position.x
        snap.posY = u.position.y
        snap.heading = u.heading
        snap.speed = u.speed
        snap.flightVelocity = u.flightVelocity
        snap.hardRadius = hard
        snap.bufferRadius = buf
        snap.moving = movingNow
        snap.anchored = anchoredNow
        snap.displaceableInContact = displaceableNow
        snap.hasMoveOrder = hasOrder
        snap.parkedClusterKey = if (u.landingMember?.parked == true) u.landingMember?.group else null
        snap.activeClusterKey = u.landingMember?.group
        snap.velX = preVelX
        snap.velY = preVelY
        snap.velSpeed = preVelSpeed
        snap.factoryExitPhasing = u.factoryExitPhasing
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
            val s = frozenUnits[k] ?: continue
            if (s.moving && s.velSpeed > 1e-6) {
                val li = s.layer.ordinal
                val hx = s.velX / s.velSpeed
                val hy = s.velY / s.velSpeed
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
    if (!frozenValid) return null
    val entry = entries[unitId] ?: return null
    return if (entry.frozenEpoch == frozenEpoch && entry.frozenIndex in 0 until frozenCount) {
        frozenUnits[entry.frozenIndex]
    } else null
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
            out.add(checkNotNull(frozenUnits[cur]))
            cur = frozenNextInCell[cur]
        }
    }
    out.sortWith(WorldSpatialIndex.FROZEN_KEY_COMPARATOR)
    return out
}


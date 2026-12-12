package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.PI


internal fun PushResolutionContext.transferRatio(pusher: MutableUnit, blocker: MutableUnit): Double? {
    val ratio = UnitContact.positiveMass(blocker)?.div(moverMass) ?: return null
    if (translations.isSettled(blocker.unitId) || support?.contains(blocker.unitId) == true || !canPush(pusher, blocker)) return null
    return ratio.takeIf { it <= UnitContact.PROVISIONAL_PUSH_MASS_RATIO }
}

internal fun PushResolutionContext.pairwiseNormalDrift(pusher: MutableUnit, pushed: MutableUnit, incomingDrift: Position): Position {
    val inLen = hypot(incomingDrift.x, incomingDrift.y)
    if (inLen <= 1e-12) return incomingDrift
    val forceStrict = translations.spatialIndex.forceStrictHardHull
    val pusherShape = pusher.definition.pairHardCoreShape(pushed.definition, forceStrict)
    val pushedShape = pushed.definition.pairHardCoreShape(pusher.definition, forceStrict)
    val bothCircles = pusherShape is MovementCollisionShape.Circle &&
        pushedShape is MovementCollisionShape.Circle
    val nx: Double
    val ny: Double
    if (bothCircles) {
        val rx = pushed.position.x - pusher.position.x
        val ry = pushed.position.y - pusher.position.y
        val rLen = hypot(rx, ry)
        if (rLen <= 1e-6) return incomingDrift
        nx = rx / rLen
        ny = ry / rLen
    } else {
        val n = CapsuleGeometry.contactNormalFirstToSecond(
            pusherShape, pusher.position, pusher.heading,
            pushedShape, pushed.position, pushed.heading,
        )
        nx = n.x
        ny = n.y
    }
    val proj = incomingDrift.x * nx + incomingDrift.y * ny
    if (proj <= inLen * 0.05) return incomingDrift
    val cross = abs(incomingDrift.x * ny - incomingDrift.y * nx)
    // Strictly collinear 1-on-1 stays bit-identical to incomingDrift
    if (cross <= inLen * 1e-6) return incomingDrift
    return Position(nx * proj, ny * proj)
}

internal fun PushResolutionContext.hasRearCompressedPeer(pusher: MutableUnit, pushed: MutableUnit, dirX: Double, dirY: Double): Boolean {
    val layer = UnitContact.layer(pushed) ?: return false
    val r = UnitContact.boundingRadius(pushed.definition.movementCollision)
    val queryR = r * 4.5
    var found = false
    translations.spatialIndex.forEachInBoundsUnordered(
        SpatialLayer.fromContact(layer),
        pushed.position.x - queryR, pushed.position.x + queryR,
        pushed.position.y - queryR, pushed.position.y + queryR,
    ) { other ->
        if (other === pusher || other === pushed || other === unit || !other.alive) return@forEachInBoundsUnordered false
        if (UnitContact.layer(other) != layer) return@forEachInBoundsUnordered false
        val dx = other.position.x - pushed.position.x
        val dy = other.position.y - pushed.position.y
        val along = dx * dirX + dy * dirY
        val across = abs(dx * (-dirY) + dy * dirX)
        val reach = r + UnitContact.boundingRadius(other.definition.movementCollision) + r * 1.5
        if (along > r * 0.4 && along <= reach && across <= reach * 0.85) {
            found = true
            return@forEachInBoundsUnordered true
        }
        false
    }
    return found
}

internal fun PushResolutionContext.chooseBuckleSign(pushed: MutableUnit, dirX: Double, dirY: Double, depth: Int): Int {
    val layer = UnitContact.layer(pushed)
    val r = maxOf(1.0, UnitContact.boundingRadius(pushed.definition.movementCollision))
    var leftDensity = 0.0
    var rightDensity = 0.0
    if (layer != null) {
        val queryR = r * 5.5
        val queryRSq = queryR * queryR
        translations.spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.fromContact(layer),
            pushed.position.x - queryR, pushed.position.x + queryR,
            pushed.position.y - queryR, pushed.position.y + queryR,
        ) { other ->
            if (other === unit || other === pushed || !other.alive) return@forEachInBoundsUnordered false
            // Only count stationary/idle neighborhood crowding in the lateral/forward hemisphere
            // so trailing active pushers never bias both wings to the same side.
            if (other.moveTarget != null) return@forEachInBoundsUnordered false
            val dx = other.position.x - pushed.position.x
            val dy = other.position.y - pushed.position.y
            val along = dx * dirX + dy * dirY
            if (along < -r * 1.5) return@forEachInBoundsUnordered false
            val distSq = dx * dx + dy * dy
            if (distSq > queryRSq) return@forEachInBoundsUnordered false
            val dist = kotlin.math.sqrt(distSq)
            val lat = dx * (-dirY) + dy * dirX
            val weight = 1.0 / (dist + r)
            if (lat < -1e-2) leftDensity += weight
            else if (lat > 1e-2) rightDensity += weight
            false
        }
    }
    return when {
        leftDensity + 0.04 < rightDensity -> -1
        rightDensity + 0.04 < leftDensity -> +1
        ((pushed.updateKey.hashCode() xor depth) and 1) == 0 -> +1
        else -> -1
    }
}

internal fun PushResolutionContext.rotateDrift(base: Position, sign: Int, cosA: Double, sinMag: Double): Position {
    val sinA = sinMag * sign
    return Position(base.x * cosA - base.y * sinA, base.x * sinA + base.y * cosA)
}

internal data class BuiltChain(
    val members: MutableList<ChainLink>,
    val connected: MutableSet<String>,
    val freeShare: Double,
    val pinned: ChainLink?,
    val pinnedByImmovable: Boolean,
    val pressureShare: Double,
    val requestedShare: Double,
)

internal fun PushResolutionContext.buildPushChain(usePairwiseNormal: Boolean): BuiltChain? {
    val ms = contacts.mapTo(mutableListOf()) { contact ->
        val ratio = transferRatio(unit, contact.blocker) ?: return null
        val linkDrift = if (usePairwiseNormal) pairwiseNormalDrift(unit, contact.blocker, drift) else drift
        ChainLink(contact.blocker, 0.0, 1, ratio, linkDrift)
    }
    val conn = ms.mapTo(mutableSetOf(unit.unitId)) { it.unit.unitId }
    var cap = maxOf(16, ms.size)
    var exhausted = BooleanArray(cap)
    // 1-shot per-member ray contact cache: `share` is strictly non-increasing and `conn` only grows
    // across BFS rounds, so scanning the spatial index ONCE at each member's initial `maxWanted`
    // captures every unit that can ever be contacted on this or any later round.
    var memberHits = arrayOfNulls<List<PushRayHit>>(cap)
    var memberMaxWanted = DoubleArray(cap)
    var memberCursor = IntArray(cap)
    var fShare = Double.POSITIVE_INFINITY
    var pin: ChainLink? = null
    var pinImmov = false
    val exactBuf = ArrayList<UnitContact.Contact>(4)
    while (fShare > 0.0) {
        // Every link sees the same share and set of connected bodies in a round.
        val share = minOf(fShare, UnitContact.shareForPressure(pressureTravel, ms))
        var nextRound: LinkedHashMap<String, ChainLink>? = null
        for (mIdx in 0 until ms.size) {
            if (exhausted[mIdx]) continue
            val member = ms[mIdx]
            if (member.contactOffset > fShare) continue
            val wanted = share - member.contactOffset
            if (wanted <= 0.0) continue
            var hits = memberHits[mIdx]
            if (hits == null) {
                val maxEnd = UnitContact.offsetAlong(member.unit.position, member.pushDrift, wanted)
                val collected = UnitContact.collectPushRayHits(member.unit, maxEnd, member.contactOffset, wanted, translations.spatialIndex, conn)
                if (collected.isEmpty()) {
                    exhausted[mIdx] = true
                    continue
                }
                hits = collected
                memberHits[mIdx] = collected
                memberMaxWanted[mIdx] = wanted
                memberCursor[mIdx] = 0
            }
            var cur = memberCursor[mIdx]
            val hitCount = hits.size
            while (cur < hitCount && hits[cur].blocker.unitId in conn) {
                cur++
            }
            memberCursor[mIdx] = cur
            if (cur >= hitCount) {
                exhausted[mIdx] = true
                continue
            }
            val firstHit = hits[cur]
            // Because `share` is strictly non-increasing, if the earliest remaining hit already
            // exceeds `share` (with generous ULP guard), no contact can occur in this or any later round.
            if (firstHit.hitOffset > share + 1e-9) {
                exhausted[mIdx] = true
                continue
            }
            val maxW = memberMaxWanted[mIdx]
            val start = member.unit.position
            exactBuf.clear()
            if (wanted == maxW) {
                val minFrac = firstHit.fraction
                val endX = start.x + member.pushDrift.x * wanted
                val endY = start.y + member.pushDrift.y * wanted
                val segLen = hypot(endX - start.x, endY - start.y)
                val firstTol = UnitContact.positionRoundoff(start, firstHit.blocker.position)
                exactBuf.add(UnitContact.Contact(minFrac, firstHit.blocker))
                var k = cur + 1
                while (k < hitCount) {
                    val h = hits[k++]
                    if ((h.fraction - minFrac) * segLen > maxOf(firstTol, UnitContact.positionRoundoff(start, h.blocker.position)) + 1e-9) {
                        // Hits are sorted by fraction; once past max possible roundoff for this map, stop.
                        if ((h.fraction - minFrac) * segLen > 1e-6) break
                    }
                    if (h.blocker.unitId in conn) continue
                    if ((h.fraction - minFrac) * segLen <= UnitContact.positionRoundoff(start, h.blocker.position)) {
                        exactBuf.add(UnitContact.Contact(h.fraction, h.blocker))
                    }
                }
                if (exactBuf.size > 1) {
                    exactBuf.sortBy { it.blocker.updateKey }
                }
            } else {
                // Re-evaluate exact sweep fraction ONLY for the 1..few earliest non-conn cached candidates
                // along the shorter `wanted` segment (zero spatial query, bit-identical to translationContacts).
                val endX = start.x + member.pushDrift.x * wanted
                val endY = start.y + member.pushDrift.y * wanted
                val driftX = endX - start.x
                val driftY = endY - start.y
                val segLen = hypot(driftX, driftY)
                val driftLen = hypot(member.pushDrift.x, member.pushDrift.y)
                var minFrac = 1.0
                var k = cur
                while (k < hitCount) {
                    val h = hits[k++]
                    if (h.hitOffset > share + 1e-7 && exactBuf.isEmpty()) break
                    if (exactBuf.isNotEmpty() &&
                        (h.hitOffset - (member.contactOffset + wanted * minFrac)) * driftLen > 1e-6
                    ) break
                    if (h.blocker.unitId in conn) continue
                    val other = h.blocker
                    val offsetX = start.x - other.position.x
                    val offsetY = start.y - other.position.y
                    val ownShape = member.unit.definition.pairHardCoreShape(other.definition, translations.spatialIndex.forceStrictHardHull)
                    val ownReach = UnitContact.boundingRadius(ownShape)
                    val otherShape = other.definition.pairHardCoreShape(member.unit.definition, translations.spatialIndex.forceStrictHardHull)
                    val otherReach = UnitContact.boundingRadius(otherShape)
                    val limit = if (ownShape is MovementCollisionShape.Circle && otherShape is MovementCollisionShape.Circle) {
                        if (offsetX * driftX + offsetY * driftY >= 0.0) 1.0
                        else {
                            val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
                            UnitContact.sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (ownReach + otherReach - rounding).coerceAtLeast(0.0), 1.0)
                        }
                    } else {
                        val ownAx: Double; val ownAy: Double; val ownHs: Double; val ownCapR: Double
                        when (ownShape) {
                            is MovementCollisionShape.Circle -> {
                                ownAx = 1.0; ownAy = 0.0; ownHs = 0.0; ownCapR = ownShape.radius
                            }
                            is MovementCollisionShape.Rectangle -> {
                                ownAx = CapsuleGeometry.spineAxisX(ownShape, member.unit.heading)
                                ownAy = CapsuleGeometry.spineAxisY(ownShape, member.unit.heading)
                                ownHs = ownShape.halfSegment
                                ownCapR = ownShape.capRadius
                            }
                        }
                        val otherAx: Double; val otherAy: Double; val otherHs: Double; val otherCapR: Double
                        when (otherShape) {
                            is MovementCollisionShape.Circle -> {
                                otherAx = 1.0; otherAy = 0.0; otherHs = 0.0; otherCapR = otherShape.radius
                            }
                            is MovementCollisionShape.Rectangle -> {
                                otherAx = CapsuleGeometry.spineAxisX(otherShape, other.heading)
                                otherAy = CapsuleGeometry.spineAxisY(otherShape, other.heading)
                                otherHs = otherShape.halfSegment
                                otherCapR = otherShape.capRadius
                            }
                        }
                        val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
                        CapsuleGeometry.sweepEntryPrim(
                            offsetX, offsetY, driftX, driftY,
                            ownAx, ownAy, ownHs, ownCapR,
                            otherAx, otherAy, otherHs, otherCapR,
                            rounding, 1.0,
                        )
                    }
                    if (limit >= 1.0) continue
                    val tol = UnitContact.positionRoundoff(start, other.position)
                    if (exactBuf.isEmpty()) {
                        minFrac = limit
                        exactBuf.add(UnitContact.Contact(limit, other))
                    } else if (limit < minFrac) {
                        minFrac = limit
                        exactBuf.removeIf { existing ->
                            (existing.fraction - minFrac) * segLen > UnitContact.positionRoundoff(start, existing.blocker.position)
                        }
                        exactBuf.add(UnitContact.Contact(limit, other))
                    } else if ((limit - minFrac) * segLen <= tol) {
                        exactBuf.add(UnitContact.Contact(limit, other))
                    }
                }
                if (exactBuf.size > 1) {
                    exactBuf.removeIf { existing ->
                        (existing.fraction - minFrac) * segLen > UnitContact.positionRoundoff(start, existing.blocker.position)
                    }
                    exactBuf.sortBy { it.blocker.updateKey }
                }
            }
            if (exactBuf.isEmpty()) {
                exhausted[mIdx] = true
                continue
            }
            for (cIdx in 0 until exactBuf.size) {
                val next = exactBuf[cIdx]
                val offset = member.contactOffset + wanted * next.fraction
                val ratio = transferRatio(member.unit, next.blocker)
                if (ratio == null || member.depth == UnitContact.MAX_PUSH_DEPTH) {
                    if (offset < fShare) {
                        fShare = offset
                        pin = member.takeIf { !translations.isSettled(next.blocker.unitId) && support?.contains(next.blocker.unitId) != true }
                        pinImmov = pin != null && ratio == null
                    }
                    continue
                }
                val nextDrift = if (usePairwiseNormal) pairwiseNormalDrift(member.unit, next.blocker, member.pushDrift) else drift
                val link = ChainLink(next.blocker, offset, member.depth + 1, ratio, nextDrift)
                val nr = nextRound ?: linkedMapOf<String, ChainLink>().also { nextRound = it }
                val previous = nr[next.blocker.unitId]
                if (previous == null || offset < previous.contactOffset) nr[next.blocker.unitId] = link
            }
        }
        val nr = nextRound ?: break
        var addedAny = false
        for (link in nr.values) {
            if (link.contactOffset > fShare) continue
            if (ms.size == cap) {
                cap = cap shl 1
                exhausted = exhausted.copyOf(cap)
                memberHits = memberHits.copyOf(cap)
                memberMaxWanted = memberMaxWanted.copyOf(cap)
                memberCursor = memberCursor.copyOf(cap)
            }
            conn += link.unit.unitId
            ms += link
            addedAny = true
        }
        if (!addedAny) break
    }
    val pShare = UnitContact.shareForPressure(pressureTravel, ms)
    return BuiltChain(ms, conn, fShare, pin, pinImmov, pShare, minOf(fShare, pShare))
}


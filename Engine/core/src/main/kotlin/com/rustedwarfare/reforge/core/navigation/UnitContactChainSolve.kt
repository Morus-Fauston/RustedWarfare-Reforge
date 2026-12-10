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


// A newer hull can be born inside its predecessor. Hold the newborn at
// first contact while the existing hull clears that overlap under pressure.
internal fun PushResolutionContext.collectSeparatingBirthIds(links: List<ConstrainedLink>): Set<String> {
    if (!departingFactory && !clearingFactoryDoorway) return emptySet()
    var ids: HashSet<String>? = null
    for (member in links) {
        val other = member.link.unit
        val sameProducer = producerId != null && other.productionOrigin?.producerId == producerId
        if ((sameProducer || clearingFactoryDoorway) &&
            rootPairBodyFor(other).overlaps(member.pairBodyFor(unit), UnitContact.subtract(unit.position, other.position))
        ) {
            if (ids == null) ids = HashSet(links.size)
            ids.add(other.unitId)
        }
    }
    return ids ?: emptySet()
}

internal fun PushResolutionContext.rootTerrainGrid(): HullTerrainGrid =
    cachedRootGrid ?: HullTerrainGrid.authoritative(map, rootTerrain).also { cachedRootGrid = it }


internal fun PushResolutionContext.solveSubChain(
    subChain: List<ConstrainedLink>,
    subConnected: Set<String>,
    rootMoveDrift: Position,
    linkDrifts: List<Position>,
    maxShare: Double,
    minRequiredShare: Double = 0.0,
): Pair<Double, List<UnitContact.Adjustment>> {
    if (maxShare <= 0.0) return 0.0 to emptyList()
    val mCount = subChain.size
    val destX = DoubleArray(mCount)
    val destY = DoubleArray(mCount)
    val requireClearEndRect = unit.nearestMoveTarget != null &&
        unit.definition.movementCollision is MovementCollisionShape.Rectangle
    fun moverEndX(share: Double): Double =
        if (separatingBirthIds.isNotEmpty()) clipped.x else clipped.x + rootMoveDrift.x * share
    fun moverEndY(share: Double): Double =
        if (separatingBirthIds.isNotEmpty()) clipped.y else clipped.y + rootMoveDrift.y * share
    var failKind = 0
    var failIdx = -1
    var hintMember = -1
    fun clearAtDirect(share: Double): Boolean {
        failKind = 0
        failIdx = -1
        val endX = moverEndX(share)
        val endY = moverEndY(share)
        val end = if (endX == unit.position.x && endY == unit.position.y) unit.position else Position(endX, endY)
        val moverTravel = UnitContact.distance(origin, end)
        if (end != unit.position) {
            if (ownLimit != null && UnitContact.exceedsDistancePrim(origin.x, origin.y, endX, endY, ownLimit)) {
                failKind = 1; return false
            }
            if (UnitContact.exceedsDistancePrim(unit.position.x, unit.position.y, endX, endY, driftLen)) {
                failKind = 1; return false
            }
        }
        for (i in 0 until mCount) {
            val member = subChain[i]
            val tr = member.link.travel(share)
            destX[i] = member.link.unit.position.x + linkDrifts[i].x * tr
            destY[i] = member.link.unit.position.y + linkDrifts[i].y * tr
        }
        // Fail-first single-member check: if the member that failed the previous evaluation
        // still fails its own travel/slot/terrain/external-contact constraints, reject in O(1)
        // without scanning earlier non-blocking members.
        val hm = hintMember
        if (hm in 0 until mCount) {
            val member = subChain[hm]
            val moved = member.link.unit
            val dx = destX[hm]
            val dy = destY[hm]
            val movedPos = moved.position
            if (dx != movedPos.x || dy != movedPos.y) {
                val limit = maxOf(member.maxTravel, moverTravel)
                if (UnitContact.exceedsDistancePrim(member.start.x, member.start.y, dx, dy, limit)) {
                    failKind = 4; failIdx = hm; return false
                }
                val destination = Position(dx, dy)
                if (!translations.containsAdjustedSlots(moved, map, destination)) {
                    failKind = 9; failIdx = hm; return false
                }
                if (!UnitContact.clearsTerrain(moved, moved.definition.movementCollision, member.body, destination, map, member.terrain, member.grid, ground, unitsById)) {
                    failKind = 5; failIdx = hm; return false
                }
                if (UnitContact.anyTranslationContact(moved, destination, translations.spatialIndex, ignoredIds = subConnected)) {
                    failKind = 6; failIdx = hm; return false
                }
            }
        }
        if (end != unit.position) {
            val rootGrid = rootTerrainGrid()
            if (!translations.containsAdjustedSlots(unit, map, end)) {
                failKind = 9; return false
            }
            if (!UnitContact.clearsTerrain(unit, unit.definition.movementCollision, rootBody, end, map, rootTerrain, rootGrid, ground, unitsById)) {
                failKind = 2; return false
            }
        }
        if (UnitContact.anyTranslationContact(unit, end, translations.spatialIndex, ignoredIds = subConnected)) {
            failKind = 3; return false
        }
        for (i in 0 until mCount) {
            val member = subChain[i]
            val moved = member.link.unit
            val dx = destX[i]
            val dy = destY[i]
            val movedPos = moved.position
            if (i != hm && (dx != movedPos.x || dy != movedPos.y)) {
                val limit = maxOf(member.maxTravel, moverTravel)
                if (UnitContact.exceedsDistancePrim(member.start.x, member.start.y, dx, dy, limit)) {
                    failKind = 4; failIdx = i; hintMember = i; return false
                }
                val destination = Position(dx, dy)
                if (!translations.containsAdjustedSlots(moved, map, destination)) {
                    failKind = 9; failIdx = i; hintMember = i; return false
                }
                if (!UnitContact.clearsTerrain(moved, moved.definition.movementCollision, member.body, destination, map, member.terrain, member.grid, ground, unitsById)) {
                    failKind = 5; failIdx = i; hintMember = i; return false
                }
                if (UnitContact.anyTranslationContact(moved, destination, translations.spatialIndex, ignoredIds = subConnected)) {
                    failKind = 6; failIdx = i; hintMember = i; return false
                }
            }
            if (!UnitContact.clearRelativePrim(
                    rootPairBodyFor(moved), unit.position.x, unit.position.y, endX, endY,
                    member.pairBodyFor(unit), movedPos.x, movedPos.y, dx, dy,
                    requireClearEnd = requireClearEndRect,
                    allowExistingOverlap = separatingBirthIds.isNotEmpty() && moved.unitId in separatingBirthIds,
                )
            ) {
                failKind = 7; failIdx = i; return false
            }
            for (j in 0 until i) {
                val earlier = subChain[j]
                val eStart = earlier.link.unit.position
                val eEndX = destX[j]
                val eEndY = destY[j]
                val earlierPairBody = earlier.pairBodyFor(moved)
                val memberPairBody = member.pairBodyFor(earlier.link.unit)
                val rSum = earlierPairBody.reach + memberPairBody.reach
                if (maxOf(eStart.x, eEndX) + rSum < minOf(movedPos.x, dx) ||
                    minOf(eStart.x, eEndX) - rSum > maxOf(movedPos.x, dx) ||
                    maxOf(eStart.y, eEndY) + rSum < minOf(movedPos.y, dy) ||
                    minOf(eStart.y, eEndY) - rSum > maxOf(movedPos.y, dy)
                ) continue
                val allowChainOverlap = departingFactory && separatingBirthIds.isNotEmpty() &&
                    earlier.link.unit.productionOrigin?.producerId == producerId &&
                    moved.productionOrigin?.producerId == producerId
                if (!UnitContact.clearRelativePrim(
                        earlierPairBody, eStart.x, eStart.y, eEndX, eEndY,
                        memberPairBody, movedPos.x, movedPos.y, dx, dy,
                        allowExistingOverlap = allowChainOverlap,
                    )
                ) {
                    failKind = 8; failIdx = i; return false
                }
            }
        }
        return true
    }
    fun buildAdjustments(actualShare: Double): List<UnitContact.Adjustment> = subChain.indices.mapNotNull { i ->
        val member = subChain[i]
        val moved = member.link.unit
        val destination = UnitContact.offsetAlong(moved.position, linkDrifts[i], member.link.travel(actualShare))
        if (UnitContact.distance(moved.position, destination) <= UnitContact.positionRoundoff(moved.position, destination)) null
        else UnitContact.Adjustment(moved, destination)
    }
    // Happy path: if maxShare is already legal, return immediately with zero overhead.
    if (clearAtDirect(maxShare)) {
        return maxShare to buildAdjustments(maxShare)
    }
    // Fail-driven analytic direct-solve (up to 3 targeted clips): solve ONLY the exact
    // failing constraint from `clearAtDirect`, avoiding wasted sweeps on non-blocking members.
    val rootConstantEnd = separatingBirthIds.isNotEmpty()
    if (rootConstantEnd && failIdx < 0 && (failKind == 2 || failKind == 3 || failKind == 9)) {
        return 0.0 to emptyList()
    }
    val rootIsRay = !rootConstantEnd && (clipped == unit.position || rootMoveDrift == drift)
    val rootBaseShare = if (clipped == unit.position) 0.0 else hardFraction
    val allZeroOffset = subChain.all { it.link.contactOffset == 0.0 }
    val strictlyMonotonic = allZeroOffset && rootIsRay &&
        origin == unit.position &&
        subChain.all { it.start == it.link.unit.position }
    var shareMax = maxShare
    var knownClear = 0.0
    var knownBlocked = maxShare
    if (strictlyMonotonic) {
        for (attempt in 0 until 3) {
            val prevShare = shareMax
            val clippedShare = computeAnalyticClippedShare(
                failKind = failKind,
                failIdx = failIdx,
                subChain = subChain,
                subConnected = subConnected,
                rootMoveDrift = rootMoveDrift,
                linkDrifts = linkDrifts,
                rootIsRay = rootIsRay,
                rootBaseShare = rootBaseShare,
                shareMax = shareMax,
                moverEndAtZeroX = moverEndX(0.0),
                moverEndAtZeroY = moverEndY(0.0),
                moverEndAtMaxX = moverEndX(shareMax),
                moverEndAtMaxY = moverEndY(shareMax),
            )
            if (!clippedShare.isFinite() || clippedShare < 0.0 || clippedShare >= prevShare * (1.0 - 1e-12)) break
            shareMax = clippedShare
            if (shareMax <= 0.0) {
                val micro = minOf(maxShare, 1e-10)
                if (micro < knownBlocked && !clearAtDirect(micro)) {
                    knownBlocked = micro
                    if (minRequiredShare > 0.0 && knownBlocked < minRequiredShare) {
                        return 0.0 to emptyList()
                    }
                }
                break
            }
            // Verify tight analytic bracket `[knownClear, knownBlocked]` around `shareMax`
            // so the canonical `[0, maxShare]` dyadic bisection O(1)-skips ~36 of 48 rounds
            // and converges to the exact bit-identical IEEE-754 root in ~12 calls.
            val hi = minOf(maxShare, shareMax * (1.0 + 1e-10) + 1e-11)
            if (clearAtDirect(shareMax)) {
                knownClear = maxOf(knownClear, shareMax)
                if (hi >= maxShare || !clearAtDirect(hi)) {
                    knownBlocked = minOf(knownBlocked, hi)
                    if (minRequiredShare > 0.0 && knownBlocked < minRequiredShare) {
                        return 0.0 to emptyList()
                    }
                }
                break
            }
            knownBlocked = minOf(knownBlocked, shareMax)
            if (minRequiredShare > 0.0 && knownBlocked < minRequiredShare) {
                return 0.0 to emptyList()
            }
            val lo = (shareMax * (1.0 - 1e-10) - 1e-11).coerceAtLeast(0.0)
            if (lo > 0.0 && clearAtDirect(lo)) {
                knownClear = maxOf(knownClear, lo)
                break
            }
        }
    }
    // Canonical `[0, maxShare]` dyadic refinement with O(1) skips outside `[knownClear, knownBlocked]`.
    var clear = 0.0
    var clearVerified = true
    var blocked = maxShare
    repeat(48) {
        val fraction = (clear + blocked) * 0.5
        if (fraction < knownClear) {
            clear = fraction
            clearVerified = false
        } else if (fraction > knownBlocked) {
            blocked = fraction
        } else if (clearAtDirect(fraction)) {
            clear = fraction
            clearVerified = true
        } else {
            blocked = fraction
        }
        if (minRequiredShare > 0.0 && blocked < minRequiredShare) return 0.0 to emptyList()
    }
    if (clear > 0.0 && !clearVerified && !clearAtDirect(clear)) {
        clear = if (knownClear > 0.0 && knownClear <= clear && clearAtDirect(knownClear)) knownClear else 0.0
    }
    return clear to buildAdjustments(clear)
}

private fun PushResolutionContext.computeAnalyticClippedShare(
    failKind: Int,
    failIdx: Int,
    subChain: List<ConstrainedLink>,
    subConnected: Set<String>,
    rootMoveDrift: Position,
    linkDrifts: List<Position>,
    rootIsRay: Boolean,
    rootBaseShare: Double,
    shareMax: Double,
    moverEndAtZeroX: Double,
    moverEndAtZeroY: Double,
    moverEndAtMaxX: Double,
    moverEndAtMaxY: Double,
): Double {
    val curTotal = rootBaseShare + shareMax
    return when (failKind) {
        1 -> if (rootIsRay) {
            val rdx = rootMoveDrift.x * shareMax
            val rdy = rootMoveDrift.y * shareMax
            var t = UnitContact.analyticDiskTravelFraction(unit.position.x, unit.position.y, clipped.x, clipped.y, rdx, rdy, driftLen)
            if (ownLimit != null) {
                t = minOf(t, UnitContact.analyticDiskTravelFraction(origin.x, origin.y, clipped.x, clipped.y, rdx, rdy, ownLimit))
            }
            shareMax * t
        } else -1.0
        2 -> if (rootIsRay && curTotal > 0.0) {
            val rootEnd = Position(moverEndAtMaxX, moverEndAtMaxY)
            val rdx = rootEnd.x - unit.position.x
            val rdy = rootEnd.y - unit.position.y
            if (rdx * rdx + rdy * rdy >= 1e-12) {
                val tTerr = UnitContact.analyticTerrainFraction(
                    unit, unit.definition.movementCollision, rootBody, rootEnd,
                    map, rootTerrain, rootTerrainGrid(), ground, unitsById,
                )
                (tTerr * curTotal - rootBaseShare).coerceAtLeast(0.0)
            } else -1.0
        } else -1.0
        3 -> if (rootIsRay && curTotal > 0.0) {
            val rootEnd = Position(moverEndAtMaxX, moverEndAtMaxY)
            val rdx = rootEnd.x - unit.position.x
            val rdy = rootEnd.y - unit.position.y
            if (rdx * rdx + rdy * rdy >= 1e-12) {
                val hit = UnitContact.translationContact(unit, rootEnd, translations.spatialIndex, ignoredIds = subConnected)
                if (hit != null && !UnitContact.isGrazingContact(unit, rootEnd, hit, translations.spatialIndex.forceStrictHardHull)) {
                    (hit.fraction * curTotal - rootBaseShare).coerceAtLeast(0.0)
                } else -1.0
            } else -1.0
        } else -1.0
        4 -> {
            val member = subChain[failIdx]
            val mOff = member.link.contactOffset
            val mt = member.link.travel(shareMax)
            if (mt > 0.0) {
                val moved = member.link.unit
                val mEnd = UnitContact.offsetAlong(moved.position, linkDrifts[failIdx], mt)
                val moverTravelUpper = maxOf(
                    hypot(origin.x - moverEndAtZeroX, origin.y - moverEndAtZeroY),
                    hypot(origin.x - moverEndAtMaxX, origin.y - moverEndAtMaxY),
                )
                val tLim = UnitContact.analyticDiskTravelFraction(
                    member.start.x, member.start.y,
                    moved.position.x, moved.position.y,
                    mEnd.x - moved.position.x, mEnd.y - moved.position.y,
                    maxOf(member.maxTravel, moverTravelUpper),
                )
                mOff + mt * tLim
            } else -1.0
        }
        5 -> {
            val member = subChain[failIdx]
            val mOff = member.link.contactOffset
            val mt = member.link.travel(shareMax)
            if (mt > 0.0) {
                val moved = member.link.unit
                val mEnd = UnitContact.offsetAlong(moved.position, linkDrifts[failIdx], mt)
                val mdx = mEnd.x - moved.position.x
                val mdy = mEnd.y - moved.position.y
                if (mdx * mdx + mdy * mdy >= 1e-12) {
                    val tTerr = UnitContact.analyticTerrainFraction(
                        moved, moved.definition.movementCollision, member.body, mEnd,
                        map, member.terrain, member.grid, ground, unitsById,
                    )
                    mOff + mt * tTerr
                } else -1.0
            } else -1.0
        }
        6 -> {
            val member = subChain[failIdx]
            val mOff = member.link.contactOffset
            val mt = member.link.travel(shareMax)
            if (mt > 0.0) {
                val moved = member.link.unit
                val mEnd = UnitContact.offsetAlong(moved.position, linkDrifts[failIdx], mt)
                val mdx = mEnd.x - moved.position.x
                val mdy = mEnd.y - moved.position.y
                if (mdx * mdx + mdy * mdy >= 1e-12) {
                    val hit = UnitContact.translationContact(moved, mEnd, translations.spatialIndex, ignoredIds = subConnected)
                    if (hit != null && !UnitContact.isGrazingContact(moved, mEnd, hit, translations.spatialIndex.forceStrictHardHull)) {
                        mOff + mt * hit.fraction
                    } else -1.0
                } else -1.0
            } else -1.0
        }
        else -> -1.0
    }
}


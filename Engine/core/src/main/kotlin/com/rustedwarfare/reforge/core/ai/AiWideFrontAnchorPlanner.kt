package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

internal data class WideFrontDispatchBucket(
    val anchor: Position,
    val unitIds: List<String>,
)

/**
 * Stateless coastal/wide-front multi-anchor offensive dispatch planner (`ENG-P029-003`).
 *
 * When a non-defensive offensive mobility cohort reaches [MIN_COHORT_UNITS] (`>= 48` units) and
 * its centroid is at least [MIN_ADVANCE_DISTANCE_PX] (`>= 360 px`) from [resolvedTarget],
 * probes 2..4 transverse wing anchors along $\hat{n}_\perp$ perpendicular to the squad advance
 * axis that strictly share the target's `minRings = 1` connected component and satisfy
 * `clearanceRings >= 2` across all surface movement types in the cohort.
 *
 * Once wing units reach their assigned flank anchor (or close within [MIN_ADVANCE_DISTANCE_PX]),
 * subsequent dispatches degrade cleanly back to the single center [resolvedTarget] so both wings
 * converge centripetally without outer-wing re-dispatch loops.
 */
internal object AiWideFrontAnchorPlanner {
    const val MIN_COHORT_UNITS: Int = 48
    const val MIN_ADVANCE_DISTANCE_PX: Double = 360.0
    private const val FOUR_ANCHOR_MIN_UNITS: Int = 112
    private const val MIN_CLEARANCE_RINGS: Int = 2
    private const val MIN_ANCHOR_SEPARATION_PX: Double = 88.0
    private const val SAME_OBJECTIVE_RADIUS_PX: Double = 130.0
    private const val SPOT_CLEAR_HOSTILE_RADIUS_PX: Double = 210.0
    private val THREE_ANCHOR_OFFSETS = doubleArrayOf(-210.0, 0.0, 210.0)
    private val FOUR_ANCHOR_OFFSETS = doubleArrayOf(-270.0, -90.0, 90.0, 270.0)
    private val LATERAL_FALLBACK_SCALES = doubleArrayOf(1.0, 0.72, 0.50)
    private val LONGITUDINAL_NUDGES = doubleArrayOf(0.0, -64.0, 64.0)

    internal fun isOrderSpotVisiblyCleared(
        prev: SquadOrderRecord,
        activelyFiring: Boolean,
        defs: Map<String, UnitDefinition>,
        tilePx: Double,
        maxCombatSightPx: Double,
        ownCombatGrid: AiCoarseUnitGrid,
        hostileGrid: AiCoarseUnitGrid,
        hostileBuildingGrid: AiCoarseUnitGrid,
    ): Boolean {
        if (activelyFiring) return false
        if (!isSpotIlluminatedAndClear(prev.target, checkBuildings = prev.target != prev.objectiveTarget, defs, tilePx, maxCombatSightPx, ownCombatGrid, hostileGrid, hostileBuildingGrid)) {
            return false
        }
        if (prev.target != prev.objectiveTarget) {
            // Do not abort an en-route wing march merely because an allied scout illuminated the empty
            // flank beach while the true objectiveTarget still holds hostile buildings/defenders or fog!
            if (!isSpotIlluminatedAndClear(prev.objectiveTarget, checkBuildings = true, defs, tilePx, maxCombatSightPx, ownCombatGrid, hostileGrid, hostileBuildingGrid)) {
                return false
            }
        }
        return true
    }

    private fun isSpotIlluminatedAndClear(
        spot: Position,
        checkBuildings: Boolean,
        defs: Map<String, UnitDefinition>,
        tilePx: Double,
        maxCombatSightPx: Double,
        ownCombatGrid: AiCoarseUnitGrid,
        hostileGrid: AiCoarseUnitGrid,
        hostileBuildingGrid: AiCoarseUnitGrid,
    ): Boolean {
        if (hostileGrid.hasAnyWithinRadius(spot.x, spot.y, SPOT_CLEAR_HOSTILE_RADIUS_PX)) return false
        if (checkBuildings && hostileBuildingGrid.hasAnyWithinRadius(spot.x, spot.y, SPOT_CLEAR_HOSTILE_RADIUS_PX)) return false
        return ownCombatGrid.anyWithinRadius(spot.x, spot.y, maxCombatSightPx) { f ->
            val sightPx = (defs[f.typeId]?.fogOfWarSightRange ?: 12) * tilePx * 0.72
            val r = max(165.0, sightPx)
            val dx = f.position.x - spot.x
            val dy = f.position.y - spot.y
            dx * dx + dy * dy <= r * r
        }
    }

    fun planDispatchBuckets(
        context: AiMatchContext,
        observation: PlayerObservation,
        eligibleUnits: List<UnitObservation>,
        resolvedTarget: Position,
        isDefenseOrder: Boolean,
        squadOrdersByUnitId: Map<String, SquadOrderRecord>,
    ): List<WideFrontDispatchBucket> {
        if (isDefenseOrder || eligibleUnits.size < MIN_COHORT_UNITS) {
            return listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        }
        // Units that have already completed a wing-split leg for this same objective must now
        // converge inward onto resolvedTarget rather than being re-split back to empty outer wings.
        val convergingIds = ArrayList<String>()
        val freshUnits = ArrayList<UnitObservation>(eligibleUnits.size)
        for (u in eligibleUnits) {
            val prev = squadOrdersByUnitId[u.unitId]
            val completedWingLegForSameObjective = prev != null &&
                !prev.isDefenseOrder &&
                prev.target != prev.objectiveTarget &&
                hypot(prev.objectiveTarget.x - resolvedTarget.x, prev.objectiveTarget.y - resolvedTarget.y) <= SAME_OBJECTIVE_RADIUS_PX
            if (completedWingLegForSameObjective) {
                convergingIds.add(u.unitId)
            } else {
                freshUnits.add(u)
            }
        }
        if (freshUnits.size < MIN_COHORT_UNITS) {
            return listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        }
        val freshBuckets = planBuckets(context, observation, freshUnits, resolvedTarget)
        if (convergingIds.isEmpty()) return freshBuckets
        if (freshBuckets.size == 1 && freshBuckets[0].anchor == resolvedTarget) {
            return listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        }
        val combined = ArrayList<WideFrontDispatchBucket>(freshBuckets.size + 1)
        combined.addAll(freshBuckets)
        combined.add(WideFrontDispatchBucket(resolvedTarget, convergingIds))
        return combined
    }

    fun planBuckets(
        context: AiMatchContext,
        observation: PlayerObservation,
        eligibleUnits: List<UnitObservation>,
        resolvedTarget: Position,
    ): List<WideFrontDispatchBucket> {
        if (eligibleUnits.size < MIN_COHORT_UNITS) {
            return listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        }
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        if (w <= 0 || h <= 0 || tw <= 0 || th <= 0) {
            return listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        }

        var sumX = 0.0
        var sumY = 0.0
        for (u in eligibleUnits) {
            sumX += u.position.x
            sumY += u.position.y
        }
        val cx = sumX / eligibleUnits.size
        val cy = sumY / eligibleUnits.size
        val dx = resolvedTarget.x - cx
        val dy = resolvedTarget.y - cy
        val dist = hypot(dx, dy)
        // Near-range centripetal convergence threshold: once the cohort centroid closes within
        // MIN_ADVANCE_DISTANCE_PX (or sits astride resolvedTarget), converge directly onto center.
        if (dist < MIN_ADVANCE_DISTANCE_PX) {
            return listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        }

        val surfaceTypes = ArrayList<MovementType>(2)
        for (u in eligibleUnits) {
            val mt = context.unitDefinitions[u.typeId]?.movement?.type ?: MovementType.LAND
            if (mt != MovementType.AIR && mt != MovementType.NONE && mt !in surfaceTypes) {
                surfaceTypes.add(mt)
            }
        }
        if (surfaceTypes.isEmpty()) {
            return listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        }

        val navChecks = ArrayList<Triple<AuthorizedNavigationTerrain, Int, Int>>(surfaceTypes.size)
        for (mt in surfaceTypes) {
            val nav = context.navigationTerrain(mt)
            val tCol = AiDomainProfile.worldToCol(resolvedTarget.x, tw, w)
            val tRow = AiDomainProfile.worldToRow(resolvedTarget.y, th, h)
            val refCell = resolveReferencePassableCell(nav, tCol, tRow, w, h)
                ?: return listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
            navChecks.add(Triple(nav, refCell.first, refCell.second))
        }

        val fwdX = dx / dist
        val fwdY = dy / dist
        val nPerpX = -fwdY
        val nPerpY = fwdX

        val marginX = tw * 2.0
        val marginY = th * 2.0
        val maxX = w * tw - marginX
        val maxY = h * th - marginY
        if (maxX <= marginX || maxY <= marginY) {
            return listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        }

        val desiredOffsets = if (eligibleUnits.size >= FOUR_ANCHOR_MIN_UNITS) FOUR_ANCHOR_OFFSETS else THREE_ANCHOR_OFFSETS
        val chosenAnchors = ArrayList<Position>(desiredOffsets.size)
        for (baseOffset in desiredOffsets) {
            val candidate = probeValidAnchor(
                resolvedTarget = resolvedTarget,
                baseOffset = baseOffset,
                fwdX = fwdX,
                fwdY = fwdY,
                nPerpX = nPerpX,
                nPerpY = nPerpY,
                minX = marginX,
                maxX = maxX,
                minY = marginY,
                maxY = maxY,
                tw = tw,
                th = th,
                w = w,
                h = h,
                navChecks = navChecks,
                existing = chosenAnchors,
            )
            if (candidate != null) {
                chosenAnchors.add(candidate)
            }
        }

        val hasOffCenterWing = chosenAnchors.any { a ->
            abs((a.x - resolvedTarget.x) * nPerpX + (a.y - resolvedTarget.y) * nPerpY) >= MIN_ANCHOR_SEPARATION_PX * 0.5
        }
        if (chosenAnchors.size < 2 || !hasOffCenterWing) {
            return listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        }

        chosenAnchors.sortBy { a -> (a.x - resolvedTarget.x) * nPerpX + (a.y - resolvedTarget.y) * nPerpY }
        val sortedUnits = eligibleUnits.sortedWith(
            compareBy<UnitObservation> { u -> (u.position.x - cx) * nPerpX + (u.position.y - cy) * nPerpY }
                .thenBy { u -> u.unitId },
        )

        val k = chosenAnchors.size
        val n = sortedUnits.size
        val buckets = ArrayList<WideFrontDispatchBucket>(k)
        for (i in 0 until k) {
            val start = (i * n) / k
            val end = ((i + 1) * n) / k
            if (end > start) {
                val ids = ArrayList<String>(end - start)
                for (j in start until end) {
                    ids.add(sortedUnits[j].unitId)
                }
                buckets.add(WideFrontDispatchBucket(chosenAnchors[i], ids))
            }
        }
        return if (buckets.size >= 2) {
            buckets
        } else {
            listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        }
    }

    private fun resolveReferencePassableCell(
        nav: AuthorizedNavigationTerrain,
        tCol: Int,
        tRow: Int,
        w: Int,
        h: Int,
    ): Pair<Int, Int>? {
        if (tCol in 0 until w && tRow in 0 until h && !nav.isBlocked(tCol, tRow)) {
            return tCol to tRow
        }
        for (r in 1..3) {
            for (dr in -r..r) {
                val nr = tRow + dr
                if (nr !in 0 until h) continue
                for (dc in -r..r) {
                    val nc = tCol + dc
                    if (nc !in 0 until w) continue
                    if (max(abs(dc), abs(dr)) != r) continue
                    if (!nav.isBlocked(nc, nr) && nav.componentId(nc, nr, 1) > 0) {
                        return nc to nr
                    }
                }
            }
        }
        return null
    }

    private fun probeValidAnchor(
        resolvedTarget: Position,
        baseOffset: Double,
        fwdX: Double,
        fwdY: Double,
        nPerpX: Double,
        nPerpY: Double,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
        tw: Int,
        th: Int,
        w: Int,
        h: Int,
        navChecks: List<Triple<AuthorizedNavigationTerrain, Int, Int>>,
        existing: List<Position>,
    ): Position? {
        val scales = if (abs(baseOffset) < 1e-3) doubleArrayOf(0.0) else LATERAL_FALLBACK_SCALES
        for (scale in scales) {
            val lat = baseOffset * scale
            for (along in LONGITUDINAL_NUDGES) {
                val px = resolvedTarget.x + nPerpX * lat + fwdX * along
                val py = resolvedTarget.y + nPerpY * lat + fwdY * along
                if (px < minX || px > maxX || py < minY || py > maxY) continue
                if (existing.any { hypot(it.x - px, it.y - py) < MIN_ANCHOR_SEPARATION_PX }) continue
                val col = AiDomainProfile.worldToCol(px, tw, w)
                val row = AiDomainProfile.worldToRow(py, th, h)
                var allLegal = true
                for ((nav, refCol, refRow) in navChecks) {
                    if (nav.isBlocked(col, row) ||
                        nav.clearanceRings(col, row) < MIN_CLEARANCE_RINGS ||
                        !nav.isConnected(refCol, refRow, col, row, 1)
                    ) {
                        allLegal = false
                        break
                    }
                }
                if (allLegal) {
                    return Position(px, py)
                }
            }
        }
        return null
    }
}

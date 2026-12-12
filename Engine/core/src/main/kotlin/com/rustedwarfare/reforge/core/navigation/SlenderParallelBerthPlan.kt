package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.WorldHandle

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt


/**
 * Continuous centripetal convergence, tangential flank sliding, bottleneck-throat protection,
 * and Cul-de-sac Stage A saturation overflow settling engine (ENG-P017-007).
 *
 * Core invariants:
 * - Zero mid-route interference: outside the bounded terminal neighborhood and not contagiously touching
 *   an already-settled peer of the same group, returns en-route immediately without mutating targets.
 * - Geodesic & clearance-aware throat protection: prevents corking 1-tile, narrow 2-tile (where two hulls
 *   cannot pass abreast), and diagonal 45-deg bottlenecks while upstream teammates (measured by flow-field
 *   geodesic distance) are still advancing, AND protects cul-de-sac mouths while interior pockets are filling.
 * - O(1) anonymous slot swap: if a shallow unit blocks a same-shape peer holding a deeper scarce-bay claim,
 *   atomically swaps their claims instead of spawning pairwise detour searches.
 * - Cross-corner saturation overflow cascade: once a pocket fills and overflow wraps around corner walls,
 *   exterior peers touching settled same-group teammates fan symmetrically along the flow-field transverse
 *   wings and cascade-settle cleanly at legal poses without deadlocking behind walls.
 */
/**
 * Deterministic side-by-side parallel lane & parallel berth layout for >= 2 slender capsule units
 * in a group order (ADR-018 / SPEC §4.1.3 / ENG-P020-001).
 *
 * Sorts slender members per movement domain by initial transverse projection so lanes never cross
 * en route and members settle side-by-side along a consistent travel heading at the destination.
 */
internal class SlenderParallelBerthPlan private constructor(
    private val entries: MutableMap<String, BerthSlot>,
    private val domainMembers: Map<MovementType, List<String>>,
    private val lockedDomains: MutableSet<MovementType> = hashSetOf(),
    private val undo: PathSearchRollback? = null,
) {
    internal data class BerthSlot(
        val lateralOffset: Double,
        val rankOffset: Double,
        val headingDeg: Double,
        val fwdX: Double,
        val fwdY: Double,
        val rightX: Double,
        val rightY: Double,
        val lateralStep: Double,
        val rankStep: Double,
    )

    fun fork(rollback: PathSearchRollback): SlenderParallelBerthPlan =
        SlenderParallelBerthPlan(entries, domainMembers, lockedDomains, rollback)

    fun hasMultiMemberBerth(unitId: String): Boolean = unitId in entries

    fun slotFor(unitId: String): BerthSlot? = entries[unitId]

    /**
     * Locks the terminal parallel berth frame to the fleet's actual arrival direction into [goal]
     * (e.g. entering a 180-degree U-bend harbor from its mouth rather than the blocked t=0 crow-flies vector).
     */
    fun lockTerminalApproachIfNeeded(
        leadUnit: MutableUnit,
        goal: Position,
        topology: PocketTopology?,
        unitsById: Map<String, MutableUnit>,
    ) {
        val curSlot = entries[leadUnit.unitId] ?: return
        val movType = UnitLocomotion.movement(leadUnit).type
        if (!lockedDomains.add(movType)) return
        undo?.record { lockedDomains.remove(movType) }

        val preferredHeading = when {
            topology != null && topology.hasPocket &&
                hypot(goal.x - topology.mouthCenter.x, goal.y - topology.mouthCenter.y) > 12.0 ->
                ScreenPlane.desired(topology.mouthCenter, goal)
            hypot(goal.x - leadUnit.position.x, goal.y - leadUnit.position.y) > 20.0 ->
                ScreenPlane.desired(leadUnit.position, goal)
            else -> curSlot.headingDeg
        }
        if (abs(ScreenPlane.difference(preferredHeading, curSlot.headingDeg)) <= 38.0) return

        val memberIds = domainMembers[movType] ?: return
        val liveUnits = memberIds.mapNotNull { unitsById[it]?.takeIf { u -> u.alive } }
        if (liveUnits.size < 2) return

        val fwd = ScreenPlane.displacement(preferredHeading, 1.0)
        val rightX = -fwd.y
        val rightY = fwd.x
        val cx = liveUnits.sumOf { it.position.x } / liveUnits.size
        val cy = liveUnits.sumOf { it.position.y } / liveUnits.size
        val maxPerRow = computeAdaptiveMaxPerRow(liveUnits.size, curSlot.lateralStep, curSlot.rankStep)
        val sorted = orderUnitsTwoStageNonCrossing(liveUnits, cx, cy, fwd.x, fwd.y, rightX, rightY, maxPerRow)
        for (idx in sorted.indices) {
            val uid = sorted[idx].unitId
            val old = entries[uid] ?: continue
            val rankIdx = idx / maxPerRow
            val rowStart = rankIdx * maxPerRow
            val rowCount = min(maxPerRow, sorted.size - rowStart)
            val colInRow = idx - rowStart
            val latOffset = (colInRow - (rowCount - 1) * 0.5) * old.lateralStep
            val alongOffset = -rankIdx * old.rankStep
            val updated = BerthSlot(
                lateralOffset = latOffset,
                rankOffset = alongOffset,
                headingDeg = preferredHeading,
                fwdX = fwd.x,
                fwdY = fwd.y,
                rightX = rightX,
                rightY = rightY,
                lateralStep = old.lateralStep,
                rankStep = old.rankStep,
            )
            entries[uid] = updated
            undo?.record { entries[uid] = old }
        }
    }

    /**
     * Computes a parallel lane offset aim around [plannedAim] while en route so slender units travel
     * in separated parallel lanes instead of cone-converging onto a single centerline.
     */
    fun enRouteLaneAim(
        unit: MutableUnit,
        plannedAim: Position,
        terrain: PlanningTerrain,
    ): Position? {
        val slot = entries[unit.unitId] ?: return null
        if (abs(slot.lateralOffset) <= 1.0) return null
        val dx = plannedAim.x - unit.position.x
        val dy = plannedAim.y - unit.position.y
        val dist = hypot(dx, dy)
        if (dist <= 18.0) return null
        val dirX = dx / dist
        val dirY = dy / dist
        val rightX = -dirY
        val rightY = dirX
        val terrainR = UnitLocomotion.terrainPassabilityRadius(unit, terrain.tileWidth, terrain.tileHeight)
        for (scale in EN_ROUTE_LANE_SCALES) {
            val cand = Position(
                plannedAim.x + rightX * (slot.lateralOffset * scale),
                plannedAim.y + rightY * (slot.lateralOffset * scale),
            )
            if (PlanningSegmentClearance.allowsClearance(terrain, unit.position, cand, terrainR)) {
                return cand
            }
        }
        return null
    }

    /**
     * Resolves a terrain-legal parallel berth `(position, headingDeg)` near [goal] on [hullGrid].
     */
    fun resolveBerthPose(
        unitId: String,
        goal: Position,
        hullGrid: HullTerrainGrid,
        shape: MovementCollisionShape,
    ): Pair<Position, Double>? {
        val slot = entries[unitId] ?: return null
        fun candidateAt(lat: Double, along: Double) = Position(
            goal.x + slot.rightX * lat + slot.fwdX * along,
            goal.y + slot.rightY * lat + slot.fwdY * along,
        )
        val primary = candidateAt(slot.lateralOffset, slot.rankOffset)
        if (UnitContact.poseFits(shape, primary, slot.headingDeg, hullGrid)) {
            return primary to slot.headingDeg
        }
        // Try nudging laterally inward or stepping back along approach vector if a shore/wall clips a berth
        for (factor in BERTH_RANK_FACTORS) {
            val along = slot.rankOffset + slot.rankStep * factor
            for (latScale in BERTH_LAT_SCALES) {
                val cand = candidateAt(slot.lateralOffset * latScale, along)
                if (UnitContact.poseFits(shape, cand, slot.headingDeg, hullGrid)) {
                    return cand to slot.headingDeg
                }
            }
        }
        return null
    }

    companion object {
        private const val SLENDER_ASPECT_THRESHOLD = 2.4
        private val EN_ROUTE_LANE_SCALES = doubleArrayOf(1.0, 0.65, 0.4)
        private val BERTH_RANK_FACTORS = doubleArrayOf(0.0, -0.45, -1.0, 0.45)
        private val BERTH_LAT_SCALES = doubleArrayOf(1.0, 0.75, 0.5, 0.0, -0.5, -1.0)

        internal fun isEligibleSlenderMember(unit: MutableUnit): Boolean {
            val s = unit.definition.movementCollision
            if (s !is MovementCollisionShape.Rectangle || s.halfSegment <= 1.0) return false
            val hardCore = unit.definition.hardCoreCollision
            return (hardCore is MovementCollisionShape.Rectangle && hardCore.halfSegment > 1.0) ||
                s.length >= s.width * SLENDER_ASPECT_THRESHOLD
        }

        internal fun computeAdaptiveMaxPerRow(unitCount: Int, lateralStep: Double, rankStep: Double): Int {
            if (unitCount <= 0) return 1
            val safeLat = max(1.0, lateralStep)
            val aspect = max(1.0, rankStep / safeLat)
            val targetCols = max(4, ceil(sqrt(unitCount.toDouble() * aspect)).toInt())
            return min(unitCount, targetCols)
        }

        internal fun orderUnitsTwoStageNonCrossing(
            units: List<MutableUnit>,
            cx: Double,
            cy: Double,
            fwdX: Double,
            fwdY: Double,
            rightX: Double,
            rightY: Double,
            maxPerRow: Int,
        ): List<MutableUnit> {
            if (units.size <= 1) return units
            val byLongitudinal = units.sortedWith(
                compareByDescending<MutableUnit> { (it.position.x - cx) * fwdX + (it.position.y - cy) * fwdY }
                    .thenBy { (it.position.x - cx) * rightX + (it.position.y - cy) * rightY }
                    .thenBy { it.unitId },
            )
            if (maxPerRow <= 1) return byLongitudinal
            val lateralComparator = compareBy<MutableUnit> { (it.position.x - cx) * rightX + (it.position.y - cy) * rightY }
                .thenBy { it.unitId }
            if (byLongitudinal.size <= maxPerRow) {
                return byLongitudinal.sortedWith(lateralComparator)
            }
            val ordered = ArrayList<MutableUnit>(byLongitudinal.size)
            var rowStart = 0
            while (rowStart < byLongitudinal.size) {
                val rowEnd = min(byLongitudinal.size, rowStart + maxPerRow)
                ordered.addAll(byLongitudinal.subList(rowStart, rowEnd).sortedWith(lateralComparator))
                rowStart = rowEnd
            }
            return ordered
        }

        fun build(click: Position, members: List<MutableUnit>): SlenderParallelBerthPlan? {
            val byType = members.filter(::isEligibleSlenderMember)
                .groupBy { UnitLocomotion.movement(it).type }

            val map = HashMap<String, BerthSlot>()
            val domainMap = HashMap<MovementType, List<String>>()
            for ((movType, groupUnits) in byType) {
                if (groupUnits.size < 2) continue
                val cx = groupUnits.sumOf { it.position.x } / groupUnits.size
                val cy = groupUnits.sumOf { it.position.y } / groupUnits.size
                val rawDx = click.x - cx
                val rawDy = click.y - cy
                val rawLen = hypot(rawDx, rawDy)
                val headingDeg = if (rawLen > 4.0) {
                    ScreenPlane.desired(Position(cx, cy), click)
                } else {
                    groupUnits.first().heading
                }
                val fwd = ScreenPlane.displacement(headingDeg, 1.0)
                val rightX = -fwd.y
                val rightY = fwd.x
                val maxWidth = groupUnits.maxOf { (it.definition.movementCollision as MovementCollisionShape.Rectangle).capRadius * 2.0 }
                val maxLength = groupUnits.maxOf { it.definition.movementCollision.boundingRadius * 2.0 }
                val lateralStep = maxWidth + max(10.0, maxWidth * 0.45)
                val rankStep = maxLength + max(14.0, maxWidth * 0.6)
                val maxPerRow = computeAdaptiveMaxPerRow(groupUnits.size, lateralStep, rankStep)
                val sorted = orderUnitsTwoStageNonCrossing(groupUnits, cx, cy, fwd.x, fwd.y, rightX, rightY, maxPerRow)
                domainMap[movType] = sorted.map { it.unitId }
                for (idx in sorted.indices) {
                    val rankIdx = idx / maxPerRow
                    val rowStart = rankIdx * maxPerRow
                    val rowCount = min(maxPerRow, sorted.size - rowStart)
                    val colInRow = idx - rowStart
                    val latOffset = (colInRow - (rowCount - 1) * 0.5) * lateralStep
                    val alongOffset = -rankIdx * rankStep
                    map[sorted[idx].unitId] = BerthSlot(
                        lateralOffset = latOffset,
                        rankOffset = alongOffset,
                        headingDeg = headingDeg,
                        fwdX = fwd.x,
                        fwdY = fwd.y,
                        rightX = rightX,
                        rightY = rightY,
                        lateralStep = lateralStep,
                        rankStep = rankStep,
                    )
                }
            }
            return if (map.isEmpty()) null else SlenderParallelBerthPlan(map, domainMap)
        }
    }
}


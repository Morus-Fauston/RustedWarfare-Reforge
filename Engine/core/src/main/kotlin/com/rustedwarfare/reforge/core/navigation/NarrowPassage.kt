package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Step

import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.tactics.approach

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal data class PassageEntry(
    val passage: NarrowPassage,
    val side: Int,
    val terrainType: MovementType,
    val commandId: String,
    val waitingSince: Long,
    val admitted: Boolean,
    val entered: Boolean,
    val surveyWidth: Double?,
    val terrain: PlanningTerrain,
    val wasWaitingAtMouth: Boolean = false,
)

/**
 * Narrow-passage opposing-traffic admission (ENG-P016-009C).
 *
 * Strictly scoped to **true single-lane opposing contention** where two mutually visible opposing flows
 * cannot fit side-by-side (`own.width + other.width > passage.width`):
 * - Uses [WorldSpatialIndex] locally around candidate units and passage mouths instead of rasterizing
 *   whole-map paths or scanning all moving units across the map.
 * - Never inspects `landingMember`, group size, or same-direction traffic; unopposed / same-direction
 *   flows (e.g., 100-unit stone matrix) receive `passageEntry == null` and zero survey interference.
 */
internal class PassageAdmission(definitions: Collection<UnitDefinition>) {
    private val twoHullWidth: Double
    private val longestHull: Double

    init {
        val shapes = definitions.filter { definition ->
            definition.building == null &&
                UnitLocomotion.routeTypes(definition).any { it != MovementType.NONE && it != MovementType.AIR }
        }.map { it.movementCollision }
        twoHullWidth = 2.0 * (shapes.maxOfOrNull(::travelWidth) ?: 0.0)
        longestHull = shapes.maxOfOrNull(::travelLength) ?: 0.0
    }

    private data class Approach(val unit: MutableUnit, val entry: PassageEntry, val width: Double)

    private val geometry = WeakHashMap<PlanningTerrain, KnownPassages>()
    private val priority = compareBy<Approach> { !it.entry.entered }
        .thenBy { !it.entry.admitted }
        .thenBy { it.entry.waitingSince }
        .thenBy { it.unit.updateKey }

    // Reusable per-step work buffers (cleared in `finally` to prevent retaining references across ticks).
    private val eligibleByIdBuf = HashMap<String, MutableUnit>(256)
    private val eligibleListBuf = ArrayList<MutableUnit>(256)
    private val ruledOutBuf = HashMap<String, Double>(64)
    private val ownTerrainBuf = HashMap<String, PlanningTerrain>(256)
    private val proposalsBuf = LinkedHashMap<String, Approach>(64)
    private var eLayerBuf = IntArray(64)
    private var eXBuf = DoubleArray(64)
    private var eYBuf = DoubleArray(64)
    private var eRBuf = DoubleArray(64)
    private var eDirXBuf = DoubleArray(64)
    private var eDirYBuf = DoubleArray(64)
    private var eAimXBuf = DoubleArray(64)
    private var eAimYBuf = DoubleArray(64)
    private var eTerrainBuf = arrayOfNulls<PlanningTerrain>(64)
    private var eOwnerBuf = arrayOfNulls<String>(64)
    private var eMoveIdBuf = arrayOfNulls<String>(64)
    private var surfIndicesBuf = IntArray(64)
    private var subIndicesBuf = IntArray(64)

    private fun ensureEligibleCapacity(needed: Int) {
        if (eLayerBuf.size >= needed) return
        var cap = max(64, eLayerBuf.size)
        while (cap < needed) cap = cap shl 1
        eLayerBuf = IntArray(cap)
        eXBuf = DoubleArray(cap)
        eYBuf = DoubleArray(cap)
        eRBuf = DoubleArray(cap)
        eDirXBuf = DoubleArray(cap)
        eDirYBuf = DoubleArray(cap)
        eAimXBuf = DoubleArray(cap)
        eAimYBuf = DoubleArray(cap)
        eTerrainBuf = arrayOfNulls(cap)
        eOwnerBuf = arrayOfNulls(cap)
        eMoveIdBuf = arrayOfNulls(cap)
        surfIndicesBuf = IntArray(cap)
        subIndicesBuf = IntArray(cap)
    }

    private class OpposingSweepContext {
        var surfCount: Int = 0
        var subCount: Int = 0
        var surfSorted: Boolean = false
        var surfMaxR: Double = 0.0
        var subSorted: Boolean = false
        var subMaxR: Double = 0.0
        var safeDelta: Double = 1.0
        var knows: ((MutableUnit, MutableUnit) -> Boolean)? = null
        fun reset(safeDelta: Double, knows: (MutableUnit, MutableUnit) -> Boolean) {
            surfCount = 0
            subCount = 0
            surfSorted = false
            surfMaxR = 0.0
            subSorted = false
            subMaxR = 0.0
            this.safeDelta = safeDelta
            this.knows = knows
        }
        fun clear() {
            knows = null
        }
    }

    private val sweepCtx = OpposingSweepContext()

    fun waitingUnits(
        units: Collection<MutableUnit>,
        spatialIndex: WorldSpatialIndex,
        step: Step,
        terrainFor: (MutableUnit, MovementType) -> PlanningTerrain,
        knows: (MutableUnit, MutableUnit) -> Boolean,
        survey: DriverPassageSurvey,
        budget: PathWorkBudget,
        entranceTracker: MutableMap<String, PassageEntry> = HashMap(),
    ): Set<String> {
        if (twoHullWidth <= 0.0) return emptySet()
        val eligibleById = eligibleByIdBuf
        val eligibleList = eligibleListBuf
        val ruledOut = ruledOutBuf
        val ownTerrain = ownTerrainBuf
        val proposals = proposalsBuf
        eligibleById.clear()
        eligibleList.clear()
        ruledOut.clear()
        ownTerrain.clear()
        proposals.clear()
        var populatedEligible = 0
        try {
        for (u in units) {
            if (isEligibleMover(u)) {
                eligibleList.add(u)
            } else {
                if (u.passageEntry != null) u.updateNavigation { it.withPassageEntry(null) }
                entranceTracker.remove(u.unitId)
            }
        }
        if (entranceTracker.isNotEmpty()) {
            for (u in eligibleList) eligibleById[u.unitId] = u
            val iter = entranceTracker.entries.iterator()
            while (iter.hasNext()) {
                val (id, prev) = iter.next()
                val u = eligibleById[id]
                if (u == null || u.originMoveId != prev.commandId) iter.remove()
            }
        }
        if (eligibleList.isEmpty()) return emptySet()

        val nEligible = eligibleList.size
        populatedEligible = nEligible
        ensureEligibleCapacity(nEligible)
        val safeDelta = if (step.delta.isFinite()) step.delta.coerceIn(0.0, 10.0) else 1.0
        sweepCtx.reset(safeDelta, knows)
        val skipMask = populateEligibleLayerTables(nEligible, eligibleList)
        val surfSkipsOpposing = (skipMask and 1) != 0
        val subSkipsOpposing = (skipMask and 2) != 0
        for (idx in 0 until nEligible) {
            val unit = eligibleList[idx]
            val type = UnitLocomotion.movement(unit).type
            val terrain = terrainFor(unit, type)
            eTerrainBuf[idx] = terrain
            // Exact O(1) open-field pruning: if unit has no active/tracked passage entry and its Chebyshev
            // obstacle clearance exceeds the full approach horizon plus half the narrow-passage max width,
            // no narrow passage can intersect the unit's lookahead segment on this step.
            if (unit.passageEntry == null && entranceTracker[unit.unitId] == null &&
                isUnitStrictlyInOpenField(unit, terrain, step.delta)
            ) {
                continue
            }
            val layerCode = eLayerBuf[idx]
            val layerSkipsOpposing = when (layerCode) {
                0 -> surfSkipsOpposing
                1 -> subSkipsOpposing
                else -> true
            }
            val forceSurvey = unit.passageEntry != null || entranceTracker[unit.unitId]?.surveyWidth != null
            val needsLazyOpposingCheck = !forceSurvey && !layerSkipsOpposing && layerCode >= 0
            val next = approach(
                unit = unit,
                terrain = terrain,
                type = type,
                step = step,
                survey = survey,
                budget = budget,
                entranceTracker = entranceTracker,
                ruledOut = ruledOut,
                allowSurvey = forceSurvey || !layerSkipsOpposing,
                lazyOpposingUnitIdx = if (needsLazyOpposingCheck) idx else -1,
                lazyOpposingLayerCode = layerCode,
            )
            if (next != null) {
                proposals[unit.unitId] = next
            } else {
                entranceTracker.remove(unit.unitId)
            }
        }
        if (proposals.isEmpty()) {
            for (u in units) if (u.passageEntry != null) u.updateNavigation { it.withPassageEntry(null) }
            return emptySet()
        }

        // Only a contested approach needs these lookup tables. The common
        // open-water pass keeps terrain results aligned with the eligible list.
        for (i in 0 until nEligible) {
            val u = eligibleList[i]
            eligibleById[u.unitId] = u
            ownTerrain[u.unitId] = checkNotNull(eTerrainBuf[i])
        }
        val additional = collectAdditionalPassageApproaches(
            proposals = proposals,
            eligibleById = eligibleById,
            ruledOut = ruledOut,
            ownTerrain = ownTerrain,
            spatialIndex = spatialIndex,
            step = step,
            terrainFor = terrainFor,
            knows = knows,
            survey = survey,
            budget = budget,
            entranceTracker = entranceTracker,
        )

        for (unit in units) if (unit.passageEntry != null) unit.updateNavigation { it.withPassageEntry(null) }
        return resolvePassageContention(proposals.values + additional, knows, entranceTracker)
        } finally {
            sweepCtx.clear()
            eligibleById.clear()
            eligibleList.clear()
            ruledOut.clear()
            ownTerrain.clear()
            proposals.clear()
            for (i in 0 until populatedEligible) {
                eTerrainBuf[i] = null
                eOwnerBuf[i] = null
                eMoveIdBuf[i] = null
            }
        }
    }

    /** Returns bitmask: bit 0 = surfSkipsOpposing, bit 1 = subSkipsOpposing. */
    private fun populateEligibleLayerTables(nEligible: Int, eligibleList: ArrayList<MutableUnit>): Int {
        val eLayer = eLayerBuf
        val eX = eXBuf
        val eY = eYBuf
        val eR = eRBuf
        val eDirX = eDirXBuf
        val eDirY = eDirYBuf
        val eAimX = eAimXBuf
        val eAimY = eAimYBuf
        val eOwner = eOwnerBuf
        val eMoveId = eMoveIdBuf
        val surfIndices = surfIndicesBuf
        var surfCount = 0
        val subIndices = subIndicesBuf
        var subCount = 0
        var surfRefX = 0.0; var surfRefY = 0.0; var surfHasRef = false; var surfAllCodir = true
        var subRefX = 0.0; var subRefY = 0.0; var subHasRef = false; var subAllCodir = true
        var surfSingleGroupMove = true; var surfGroupOwner: String? = null; var surfGroupMoveId: String? = null
        var subSingleGroupMove = true; var subGroupOwner: String? = null; var subGroupMoveId: String? = null
        for (idx in 0 until nEligible) {
            eLayer[idx] = -1
            val u = eligibleList[idx]
            val cl = UnitContact.layer(u) ?: continue
            val oAim = u.pathPoints.firstOrNull() ?: u.moveTarget ?: continue
            val oGoal = u.moveTarget ?: oAim
            val ux = u.position.x
            val uy = u.position.y
            val gx = oGoal.x - ux
            val gy = oGoal.y - uy
            val glen = kotlin.math.sqrt(gx * gx + gy * gy)
            val dx = if (glen > 1e-6) gx / glen else 0.0
            val dy = if (glen > 1e-6) gy / glen else 0.0
            val ax = oAim.x - ux
            val ay = oAim.y - uy
            val alen = kotlin.math.sqrt(ax * ax + ay * ay)
            val adx = if (alen > 1e-6) ax / alen else dx
            val ady = if (alen > 1e-6) ay / alen else dy
            eX[idx] = ux
            eY[idx] = uy
            eR[idx] = u.definition.movementCollision.boundingRadius
            eDirX[idx] = dx
            eDirY[idx] = dy
            eAimX[idx] = adx
            eAimY[idx] = ady
            eOwner[idx] = u.ownerPlayerId
            eMoveId[idx] = u.originMoveId
            if (cl == ContactLayer.SURFACE) {
                eLayer[idx] = 0
                surfIndices[surfCount++] = idx
                if (surfSingleGroupMove) {
                    if (surfGroupOwner == null) {
                        surfGroupOwner = u.ownerPlayerId
                        surfGroupMoveId = u.originMoveId
                    } else if (u.ownerPlayerId != surfGroupOwner || u.originMoveId != surfGroupMoveId) {
                        surfSingleGroupMove = false
                    }
                }
                if (surfAllCodir) {
                    if (!surfHasRef) {
                        if (glen > 1e-6) {
                            surfRefX = dx; surfRefY = dy; surfHasRef = true
                            if (adx * surfRefX + ady * surfRefY < 0.83) surfAllCodir = false
                        } else surfAllCodir = false
                    } else if (dx * surfRefX + dy * surfRefY < 0.83 || adx * surfRefX + ady * surfRefY < 0.83) {
                        surfAllCodir = false
                    }
                }
            } else {
                eLayer[idx] = 1
                subIndices[subCount++] = idx
                if (subSingleGroupMove) {
                    if (subGroupOwner == null) {
                        subGroupOwner = u.ownerPlayerId
                        subGroupMoveId = u.originMoveId
                    } else if (u.ownerPlayerId != subGroupOwner || u.originMoveId != subGroupMoveId) {
                        subSingleGroupMove = false
                    }
                }
                if (subAllCodir) {
                    if (!subHasRef) {
                        if (glen > 1e-6) {
                            subRefX = dx; subRefY = dy; subHasRef = true
                            if (adx * subRefX + ady * subRefY < 0.83) subAllCodir = false
                        } else subAllCodir = false
                    } else if (dx * subRefX + dy * subRefY < 0.83 || adx * subRefX + ady * subRefY < 0.83) {
                        subAllCodir = false
                    }
                }
            }
        }
        sweepCtx.surfCount = surfCount
        sweepCtx.subCount = subCount
        return (if (surfAllCodir || surfSingleGroupMove) 1 else 0) or
            (if (subAllCodir || subSingleGroupMove) 2 else 0)
    }

    private fun isUnitStrictlyInOpenField(unit: MutableUnit, terrain: PlanningTerrain, delta: Double): Boolean {
        val minTile = min(terrain.tileWidth, terrain.tileHeight).toDouble()
        val tile = max(terrain.tileWidth, terrain.tileHeight).toDouble()
        val shape = unit.definition.movementCollision
        val mv = UnitLocomotion.movement(unit)
        val travel = UnitLocomotion.effectiveMaximumSpeed(unit, mv) * delta
        val turnRoom = if (longestHull > tile) longestHull + tile else tile
        val maxHorizon = turnRoom + travelLength(shape) * 0.5 + travel + tile + shape.boundingRadius
        val safeRings = ceil((maxHorizon + twoHullWidth * 0.5) / minTile).toInt() + 2
        val uCol = kotlin.math.floor(unit.position.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val uRow = kotlin.math.floor(unit.position.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
        return terrain.clearanceRings(uCol, uRow) >= safeRings
    }

    private fun collectAdditionalPassageApproaches(
        proposals: LinkedHashMap<String, Approach>,
        eligibleById: HashMap<String, MutableUnit>,
        ruledOut: HashMap<String, Double>,
        ownTerrain: HashMap<String, PlanningTerrain>,
        spatialIndex: WorldSpatialIndex,
        step: Step,
        terrainFor: (MutableUnit, MovementType) -> PlanningTerrain,
        knows: (MutableUnit, MutableUnit) -> Boolean,
        survey: DriverPassageSurvey,
        budget: PathWorkBudget,
        entranceTracker: MutableMap<String, PassageEntry>,
    ): ArrayList<Approach> {
        val identified = proposals.values.groupBy { it.entry.passage }
        val additional = ArrayList<Approach>()
        for ((passage, leaders) in identified) {
            val entry = leaders.first().entry
            val (minX, maxX, minY, maxY) = passageSearchBounds(passage, entry.terrain, step.delta)
            for (layer in listOf(SpatialLayer.SURFACE, SpatialLayer.SUBMERGED)) {
                val localUnits = spatialIndex.queryBounds(layer, minX, maxX, minY, maxY)
                for (i in 0 until localUnits.size) {
                    val unit = localUnits[i]
                    if (eligibleById[unit.unitId] == null) continue
                    if (proposals[unit.unitId]?.entry?.passage == passage) continue
                    val type = UnitLocomotion.movement(unit).type
                    if (type == entry.terrainType && (entry.surveyWidth == null || ruledOut[unit.unitId] == entry.surveyWidth)) continue
                    val sharedTerrain = if (type == entry.terrainType) {
                        ownTerrain.getOrPut(unit.unitId) { terrainFor(unit, type) }
                    } else null
                    if (entry.surveyWidth != null && sharedTerrain === entry.terrain &&
                        !withinSurveyReach(unit, passage, sharedTerrain, step.delta)
                    ) continue
                    val width = travelWidth(unit.definition.movementCollision)
                    if (leaders.none { other ->
                            width + other.width > passage.width &&
                                UnitContact.shareLayer(unit, other.unit) &&
                                knows(unit, other.unit) &&
                                knows(other.unit, unit)
                        }
                    ) continue
                    val next = approach(
                        unit = unit,
                        terrain = sharedTerrain ?: terrainFor(unit, entry.terrainType),
                        type = entry.terrainType,
                        step = step,
                        survey = survey,
                        budget = budget,
                        entranceTracker = entranceTracker,
                        required = entry,
                        allowSurvey = true,
                    ) ?: continue
                    additional.add(next)
                }
            }
        }
        return additional
    }

    private fun resolvePassageContention(
        allApproaches: List<Approach>,
        knows: (MutableUnit, MutableUnit) -> Boolean,
        entranceTracker: MutableMap<String, PassageEntry>,
    ): HashSet<String> {
        val waiting = HashSet<String>()
        val byPassage = allApproaches.groupBy { it.entry.passage }
        val side0 = ArrayList<Approach>()
        val side1 = ArrayList<Approach>()
        for (approaches in byPassage.values) {
            side0.clear()
            side1.clear()
            var maxW0 = 0.0
            var maxW1 = 0.0
            for (i in 0 until approaches.size) {
                val a = approaches[i]
                if (a.entry.side == 0) {
                    side0.add(a)
                    if (a.width > maxW0) maxW0 = a.width
                } else {
                    side1.add(a)
                    if (a.width > maxW1) maxW1 = a.width
                }
            }
            val passageWidth = approaches[0].entry.passage.width
            var hasOpposingSingleLaneContention = false
            if (side0.isNotEmpty() && side1.isNotEmpty() && maxW0 + maxW1 > passageWidth) {
                outer@ for (i in 0 until side0.size) {
                    val a = side0[i]
                    if (a.width + maxW1 <= passageWidth) continue
                    for (j in 0 until side1.size) {
                        val b = side1[j]
                        if (a.width + b.width > passageWidth &&
                            UnitContact.shareLayer(a.unit, b.unit) &&
                            knows(a.unit, b.unit) &&
                            knows(b.unit, a.unit)
                        ) {
                            hasOpposingSingleLaneContention = true
                            break@outer
                        }
                    }
                }
            }

            for (i in 0 until approaches.size) {
                val own = approaches[i]
                if (hasOpposingSingleLaneContention) {
                    val opposing = if (own.entry.side == 0) side1 else side0
                    var blocked = false
                    for (j in 0 until opposing.size) {
                        val other = opposing[j]
                        if (own.width + other.width > passageWidth &&
                            UnitContact.shareLayer(own.unit, other.unit) &&
                            knows(own.unit, other.unit) &&
                            knows(other.unit, own.unit) &&
                            priority.compare(other, own) < 0
                        ) {
                            blocked = true
                            break
                        }
                    }
                    val updated = own.entry.copy(
                        admitted = !blocked,
                        wasWaitingAtMouth = own.entry.wasWaitingAtMouth || (blocked && !own.entry.entered),
                    )
                    if (own.unit.passageEntry == null || blocked) {
                        own.unit.updateNavigation { it.withPassageEntry(updated) }
                        entranceTracker[own.unit.unitId] = updated
                    }
                    if (blocked) waiting += own.unit.unitId
                } else if (own.entry.wasWaitingAtMouth && !own.entry.entered) {
                    // Preserve mouth re-alignment for a mover that side-stepped while waiting,
                    // until its hull enters the passage cleanly.
                    val updated = own.entry.copy(admitted = true, wasWaitingAtMouth = true)
                    if (own.unit.passageEntry == null) {
                        own.unit.updateNavigation { it.withPassageEntry(updated) }
                        entranceTracker[own.unit.unitId] = updated
                    }
                } else {
                    // Unopposed / same-direction flow: keep `unit.passageEntry == null` (zero locomotion interference)
                    // while passively remembering `waitingSince` and `entered` in `entranceTracker` in case an
                    // opposing mover starts or arrives on a subsequent step.
                    entranceTracker[own.unit.unitId] = own.entry.copy(admitted = false, wasWaitingAtMouth = false)
                }
            }
        }
        return waiting
    }

    private fun ensureSortedByX(indices: IntArray, count: Int): Double {
        val eX = eXBuf
        val eR = eRBuf
        var maxR = 0.0
        for (i in 0 until count) {
            val r = eR[indices[i]]
            if (r > maxR) maxR = r
        }
        // Insertion sort on indices by eX[idx]: nearly sorted across ticks -> O(N) best case, zero allocation.
        for (i in 1 until count) {
            val keyIdx = indices[i]
            val keyX = eX[keyIdx]
            var j = i - 1
            while (j >= 0 && eX[indices[j]] > keyX) {
                indices[j + 1] = indices[j]
                j--
            }
            indices[j + 1] = keyIdx
        }
        return maxR
    }

    private fun checkLazyOpposing(unitIdx: Int, unit: MutableUnit, layerCode: Int): Boolean {
        val indices = if (layerCode == 0) surfIndicesBuf else subIndicesBuf
        val count = if (layerCode == 0) sweepCtx.surfCount else sweepCtx.subCount
        val maxLayerR = if (layerCode == 0) {
            if (!sweepCtx.surfSorted) {
                sweepCtx.surfMaxR = ensureSortedByX(indices, count)
                sweepCtx.surfSorted = true
            }
            sweepCtx.surfMaxR
        } else {
            if (!sweepCtx.subSorted) {
                sweepCtx.subMaxR = ensureSortedByX(indices, count)
                sweepCtx.subSorted = true
            }
            sweepCtx.subMaxR
        }
        return hasNearbyOpposingMoverSortedX(
            unitIdx = unitIdx,
            unit = unit,
            eligibleList = eligibleListBuf,
            sortedIndices = indices,
            layerCount = count,
            maxLayerR = maxLayerR,
            eX = eXBuf,
            eY = eYBuf,
            eR = eRBuf,
            eDirX = eDirXBuf,
            eDirY = eDirYBuf,
            eAimX = eAimXBuf,
            eAimY = eAimYBuf,
            eOwner = eOwnerBuf,
            eMoveId = eMoveIdBuf,
            safeDelta = sweepCtx.safeDelta,
            knows = checkNotNull(sweepCtx.knows),
        )
    }

    private fun isEligibleMover(u: MutableUnit): Boolean =
        u.alive && u.carriedBy == null && u.attachment == null && u.birthRemaining == 0f &&
            !u.factoryExitPhasing &&
            u.originMoveId != null && u.pathPoints.isNotEmpty() &&
            u.motionContract?.allowPassageYield == true &&
            UnitLocomotion.movement(u).type.let { type -> type != MovementType.AIR && type != MovementType.NONE }

    /**
     * Exact precomputed-array scan over eligible movers on the same contact layer: matches
     * `spatialIndex.forEachInBoundsUnordered` bounds (`ox + or >= ux - reach && ox - or <= ux + reach && ...`)
     * without repeated spatial-grid hash lookups, non-mover visits, or per-pair `sqrt` recomputations.
     */
    private fun hasNearbyOpposingMoverSortedX(
        unitIdx: Int,
        unit: MutableUnit,
        eligibleList: ArrayList<MutableUnit>,
        sortedIndices: IntArray,
        layerCount: Int,
        maxLayerR: Double,
        eX: DoubleArray,
        eY: DoubleArray,
        eR: DoubleArray,
        eDirX: DoubleArray,
        eDirY: DoubleArray,
        eAimX: DoubleArray,
        eAimY: DoubleArray,
        eOwner: Array<String?>,
        eMoveId: Array<String?>,
        safeDelta: Double,
        knows: (MutableUnit, MutableUnit) -> Boolean,
    ): Boolean {
        val ux = eX[unitIdx]
        val uy = eY[unitIdx]
        val dirX = eDirX[unitIdx]
        val dirY = eDirY[unitIdx]
        val aimX = eAimX[unitIdx]
        val aimY = eAimY[unitIdx]
        val maxSpd = UnitLocomotion.effectiveMaximumSpeed(unit, UnitLocomotion.movement(unit))
        val reach = max(320.0, longestHull * 3.5 + maxSpd * safeDelta * 4.0 + 180.0)
        val minX = ux - reach
        val maxX = ux + reach
        val minY = uy - reach
        val maxY = uy + reach
        val xSearchLo = minX - maxLayerR
        val xSearchHi = maxX + maxLayerR
        // Binary search first index with eX[sortedIndices[lo]] >= xSearchLo
        var lo = 0
        var hi = layerCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (eX[sortedIndices[mid]] < xSearchLo) lo = mid + 1 else hi = mid
        }
        val uOwner = unit.ownerPlayerId
        val uMoveId = unit.originMoveId
        var k = lo
        while (k < layerCount) {
            val oIdx = sortedIndices[k++]
            val ox = eX[oIdx]
            if (ox > xSearchHi) break
            if (oIdx == unitIdx) continue
            val oMoveId = eMoveId[oIdx]
            val oOwner = eOwner[oIdx]
            if ((oMoveId === uMoveId || oMoveId == uMoveId) && (oOwner === uOwner || oOwner == uOwner)) continue
            val or = eR[oIdx]
            if (ox + or < minX || ox - or > maxX) continue
            val oy = eY[oIdx]
            if (oy + or < minY || oy - or > maxY) continue
            val goalDot = dirX * eDirX[oIdx] + dirY * eDirY[oIdx]
            val aimDot = aimX * eAimX[oIdx] + aimY * eAimY[oIdx]
            if (goalDot >= 0.35 && aimDot >= 0.35) continue
            val other = eligibleList[oIdx]
            if (knows(unit, other) && knows(other, unit)) return true
        }
        return false
    }

    private data class BoxBounds(val minX: Double, val maxX: Double, val minY: Double, val maxY: Double)

    private fun passageSearchBounds(passage: NarrowPassage, terrain: PlanningTerrain, delta: Double): BoxBounds {
        val m0 = passage.mouths[0]
        val m1 = passage.mouths[1]
        val tile = max(terrain.tileWidth, terrain.tileHeight).toDouble()
        val safeDelta = if (delta.isFinite()) delta.coerceIn(0.0, 10.0) else 1.0
        val pad = longestHull * 2.5 + tile * 4.5 + max(4.0, safeDelta) * 6.0
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (m in listOf(m0, m1)) {
            if (m.horizontal) {
                minX = min(minX, m.plane - pad)
                maxX = max(maxX, m.plane + pad)
                minY = min(minY, m.low - pad)
                maxY = max(maxY, m.high + pad)
            } else {
                minX = min(minX, m.low - pad)
                maxX = max(maxX, m.high + pad)
                minY = min(minY, m.plane - pad)
                maxY = max(maxY, m.plane + pad)
            }
        }
        return BoxBounds(minX, maxX, minY, maxY)
    }

    private fun withinSurveyReach(unit: MutableUnit, passage: NarrowPassage, terrain: PlanningTerrain, delta: Double): Boolean {
        val mouth = passage.mouths[0]
        val far = passage.mouths[1]
        val tile = maxOf(terrain.tileWidth, terrain.tileHeight).toDouble()
        val travel = UnitLocomotion.effectiveMaximumSpeed(unit, UnitLocomotion.movement(unit)) * delta
        val reach = longestHull * 2.0 + tile * 3.0 + travel
        val along = if (mouth.horizontal) unit.position.x else unit.position.y
        val across = if (mouth.horizontal) unit.position.y else unit.position.x
        return along >= minOf(mouth.plane, far.plane) - reach && along <= maxOf(mouth.plane, far.plane) + reach &&
            across >= mouth.low - reach && across <= mouth.high + reach
    }

    private fun approach(
        unit: MutableUnit,
        terrain: PlanningTerrain,
        type: MovementType,
        step: Step,
        survey: DriverPassageSurvey,
        budget: PathWorkBudget,
        entranceTracker: Map<String, PassageEntry>,
        required: PassageEntry? = null,
        ruledOut: MutableMap<String, Double>? = null,
        allowSurvey: Boolean = true,
        lazyOpposingUnitIdx: Int = -1,
        lazyOpposingLayerCode: Int = -1,
    ): Approach? {
        val tile = maxOf(terrain.tileWidth, terrain.tileHeight).toDouble()
        val minTile = minOf(terrain.tileWidth, terrain.tileHeight).toDouble()
        if (twoHullWidth <= minTile) return null
        val shape = unit.definition.movementCollision
        val width = travelWidth(shape)
        if (width <= 0.0) return null
        val command = checkNotNull(unit.originMoveId)
        val previous = (unit.passageEntry ?: entranceTracker[unit.unitId])?.takeIf {
            it.commandId == command && it.terrainType == type && it.terrain === terrain
        }
        val halfX = axialHalf(shape, unit.heading, true)
        val halfY = axialHalf(shape, unit.heading, false)
        if (previous?.entered == true && (required == null || previous.passage == required.passage)) {
            val passage = previous.passage
            val outlet = passage.mouths[1 - previous.side]
            if (passage.overlaps(unit.position, halfX, halfY) ||
                outlet.overlapsOutlet(unit.position, halfX, halfY, maxOf(tile, travelLength(shape)) / 2.0)
            ) {
                return Approach(unit, previous, width)
            }
        }

        val movement = UnitLocomotion.movement(unit)
        val travel = UnitLocomotion.effectiveMaximumSpeed(unit, movement) * step.delta
        val turnRoom = if (longestHull > tile) longestHull + tile else tile
        val gate = turnRoom + travelLength(shape) / 2.0 + travel
        val horizon = gate + tile + maxOf(halfX, halfY)
        val increment = minTile / 2.0
        var known: KnownPassages? = null
        val wideRingsThreshold = ceil(twoHullWidth / minTile).toInt()
        val driverWidth = 2.0 * width
        val localWidth = if (!allowSurvey) null else if (required != null) required.surveyWidth else driverWidth.takeIf {
            shape is MovementCollisionShape.Circle && it < twoHullWidth && it > minTile
        }
        // 0 = undecided (call checkLazyOpposing on first candidate tile), 1 = allowed, -1 = denied
        var surveyDecision = if (localWidth == null) -1 else if (lazyOpposingUnitIdx < 0) 1 else 0
        var masked = false
        var lastColumn = Int.MIN_VALUE
        var lastRow = Int.MIN_VALUE
        var checked: HashSet<NarrowPassage>? = null
        var from = unit.position
        var distance = 0.0
        val path = unit.pathPoints
        for (pathIndex in path.indices) {
            val target = path[pathIndex]
            val dx = target.x - from.x
            val dy = target.y - from.y
            val length = kotlin.math.sqrt(dx * dx + dy * dy)
            if (length == 0.0) continue
            val limit = minOf(length, horizon - distance)
            val samples = ceil(limit / increment).toInt().coerceAtLeast(1)
            val back = if (distance == 0.0) maxOf(halfX, halfY) else 0.0
            val backSamples = ceil(back / increment).toInt()
            for (index in -backSamples..samples) {
                val offset = if (index < 0) maxOf(index * increment, -back) else limit * index / samples
                val fraction = offset / length
                val column = kotlin.math.floor((from.x + dx * fraction) / terrain.tileWidth).toInt()
                val row = kotlin.math.floor((from.y + dy * fraction) / terrain.tileHeight).toInt()
                if (column == lastColumn && row == lastRow) continue
                lastColumn = column
                lastRow = row
                val shared = required?.takeIf { it.terrain === terrain }
                val tileInfo = if (shared == null && required?.surveyWidth == null) {
                    if (column in 0 until terrain.widthTiles && row in 0 until terrain.heightTiles &&
                        terrain.clearanceRings(column, row) >= wideRingsThreshold
                    ) {
                        KnownPassages.WIDE_TILE
                    } else {
                        val k = known ?: geometry.getOrPut(terrain) { KnownPassages(twoHullWidth) }.also { known = it }
                        k.tileAt(terrain, column, row)
                    }
                } else null
                val global = tileInfo?.passage
                val passage = when {
                    shared != null -> shared.passage.takeIf { it.contains(column, row) }
                    global != null -> {
                        masked = true
                        global
                    }
                    localWidth == null -> null
                    required == null && tileInfo?.wideBay == true -> null
                    else -> {
                        if (surveyDecision == 0) {
                            surveyDecision = if (checkLazyOpposing(lazyOpposingUnitIdx, unit, lazyOpposingLayerCode)) 1 else -1
                        }
                        if (surveyDecision > 0) survey.at(terrain, column, row, localWidth, budget) else null
                    }
                } ?: continue
                val seen = checked ?: HashSet<NarrowPassage>(4).also { checked = it }
                if (!seen.add(passage) || (required?.let { it.passage != passage } ?: (passage.width < width))) continue
                val inside = passage.overlaps(unit.position, halfX, halfY)
                val side = passage.entryAlong(unit.position, unit.pathPoints, inside) ?: continue
                if (!inside && passage.mouths[side].depth(unit.position) !in 0.0..gate) continue
                val entry = previous?.takeIf { it.passage == passage && it.side == side }
                    ?: PassageEntry(
                        passage = passage,
                        side = side,
                        terrainType = type,
                        commandId = command,
                        waitingSince = step.stepIndex,
                        admitted = false,
                        entered = false,
                        surveyWidth = localWidth.takeIf { global == null },
                        terrain = terrain,
                    )
                return Approach(unit, entry.copy(entered = inside), width)
            }
            distance += length
            if (distance >= horizon) break
            from = target
        }
        if (previous != null && previous.wasWaitingAtMouth && (required == null || previous.passage == required.passage)) {
            val passage = previous.passage
            val inside = passage.overlaps(unit.position, halfX, halfY)
            val mouth = passage.mouths[previous.side]
            val depth = mouth.depth(unit.position)
            val across = if (mouth.horizontal) unit.position.y else unit.position.x
            val stagePad = maxOf(tile * 2.5, width * 2.5)
            if (inside || (depth in -width..(gate + tile * 2.5) && across in (mouth.low - stagePad)..(mouth.high + stagePad))) {
                return Approach(unit, previous.copy(entered = inside), width)
            }
        }
        if (localWidth != null && surveyDecision > 0 && !masked && !survey.shortOfBudget) ruledOut?.put(unit.unitId, localWidth)
        return null
    }

    private fun travelWidth(shape: MovementCollisionShape): Double = when (shape) {
        is MovementCollisionShape.Circle -> shape.radius * 2.0
        is MovementCollisionShape.Rectangle -> shape.width
    }

    private fun travelLength(shape: MovementCollisionShape): Double = when (shape) {
        is MovementCollisionShape.Circle -> shape.radius * 2.0
        is MovementCollisionShape.Rectangle -> maxOf(shape.length, shape.width)
    }

    private fun axialHalf(shape: MovementCollisionShape, heading: Double, horizontal: Boolean): Double = when (shape) {
        is MovementCollisionShape.Circle -> shape.radius
        is MovementCollisionShape.Rectangle -> {
            val along = if (horizontal) CapsuleGeometry.spineAxisX(shape, heading) else CapsuleGeometry.spineAxisY(shape, heading)
            abs(along) * shape.halfSegment + shape.capRadius
        }
    }
}

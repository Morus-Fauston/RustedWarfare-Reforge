package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.*
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

internal const val MAX_CENTRIFUGAL_EJECT_WAVE = 6
private const val CENTRIFUGAL_SATURATION_THRESHOLD = 3
private const val CENTRIFUGAL_BACKOFF_MODULO = 6L
private val CENTRIFUGAL_FAN_ANGLES = doubleArrayOf(0.0, -0.26, 0.26, -0.50, 0.50, -0.72, 0.72)
private val CENTRIFUGAL_PROBE_ANGLES = doubleArrayOf(0.0, 0.55, -0.55, 1.10, -1.10, 1.65, -1.65, 2.25, -2.25, Math.PI)
private val CENTRIFUGAL_BLOCKER_ANGLES = doubleArrayOf(0.0, 0.65, -0.65, 1.25, -1.25)
private val CENTRIFUGAL_STEP_SCALES = doubleArrayOf(1.0, 0.55)

private class EjectionScratch {
    var map: MapDefinition? = null
    var buildingTerrain: BuildingTerrain? = null
    var collisionMap: MapDefinition? = null
    var spatialIndex: WorldSpatialIndex? = null
    var units: Map<String, MutableUnit>? = null
    var soa: NavStepSoA? = null
    var delta: Double = 0.0
    var maxStepCap: Double = 0.0
    var stepIndex: Long = 0L
    var canEjectInside: ((MutableUnit) -> Boolean)? = null
    var canDisplace: ((MutableUnit) -> Boolean)? = null
    var onRelocated: ((MutableUnit) -> Unit)? = null

    var fac: MutableUnit? = null
    var facCells: Set<Pair<Int, Int>> = emptySet()
    var isNativeSea: Boolean = false
    var west: Double = 0.0
    var east: Double = 0.0
    var north: Double = 0.0
    var south: Double = 0.0
    var cx: Double = 0.0
    var cy: Double = 0.0
    var halfDiag: Double = 0.0
    var facDoorOverflowBlocked: Boolean = false
    var stationaryApronCount: Int = 0

    var neighborhoodMoved: Boolean = false
    var hitDisplacedThisTick: Boolean = false
    var hitWaveDepthOverflow: Boolean = false
    var peerBlockedMask: Int = 0

    val liveBuildingsBuf: ArrayList<MutableUnit> = ArrayList(32)
    val insideBuf: ArrayList<MutableUnit> = ArrayList(16)
    val peersBuf: ArrayList<MutableUnit> = ArrayList(8)
    val newBlockersBuf: ArrayList<MutableUnit> = ArrayList(8)
    val waveBuf: ArrayList<MutableUnit> = ArrayList(MAX_CENTRIFUGAL_EJECT_WAVE)
    val discoveredBuf: ArrayList<MutableUnit> = ArrayList(8)
    val bNeighborsBuf: ArrayList<MutableUnit> = ArrayList(16)
    val waveSetUnits: Array<MutableUnit?> = arrayOfNulls(MAX_CENTRIFUGAL_EJECT_WAVE + 2)
    var waveSetCount: Int = 0
    val plannedUnits: Array<MutableUnit?> = arrayOfNulls(MAX_CENTRIFUGAL_EJECT_WAVE + 2)
    val plannedPositions: Array<Position?> = arrayOfNulls(MAX_CENTRIFUGAL_EJECT_WAVE + 2)
    var plannedCount: Int = 0
    var displacedStamp: IntArray = IntArray(128)
    var stepStamp: Int = 1
    val displacedUnslotted: ArrayList<MutableUnit> = ArrayList(4)

    fun beginStep(requiredSlots: Int) {
        if (requiredSlots > displacedStamp.size) {
            var cap = displacedStamp.size
            while (cap < requiredSlots) cap = cap shl 1
            displacedStamp = IntArray(cap)
            stepStamp = 1
        } else {
            stepStamp++
            if (stepStamp <= 0) {
                displacedStamp.fill(0)
                stepStamp = 1
            }
        }
        displacedUnslotted.clear()
    }

    fun isDisplaced(index: WorldSpatialIndex, unit: MutableUnit): Boolean {
        val slot = index.navSlotOf(unit.unitId)
        if (slot >= 0 && slot < displacedStamp.size) return displacedStamp[slot] == stepStamp
        for (i in 0 until displacedUnslotted.size) if (displacedUnslotted[i] === unit) return true
        return false
    }

    fun markDisplaced(index: WorldSpatialIndex, unit: MutableUnit) {
        val slot = index.navSlotOf(unit.unitId)
        if (slot >= 0 && slot < displacedStamp.size) displacedStamp[slot] = stepStamp else displacedUnslotted.add(unit)
    }

    fun clearWaveSet() {
        for (i in 0 until waveSetCount) waveSetUnits[i] = null
        waveSetCount = 0
    }

    fun inWaveSet(unit: MutableUnit): Boolean {
        for (i in 0 until waveSetCount) if (waveSetUnits[i] === unit) return true
        return false
    }

    fun addToWaveSet(unit: MutableUnit): Boolean {
        if (inWaveSet(unit)) return false
        waveSetUnits[waveSetCount++] = unit
        return true
    }

    fun clearPlanned() {
        for (i in 0 until plannedCount) { plannedUnits[i] = null; plannedPositions[i] = null }
        plannedCount = 0
    }

    fun putPlanned(unit: MutableUnit, pos: Position) {
        plannedUnits[plannedCount] = unit; plannedPositions[plannedCount] = pos; plannedCount++
    }

    fun plannedPositionOf(unit: MutableUnit): Position? {
        for (i in 0 until plannedCount) if (plannedUnits[i] === unit) return plannedPositions[i]
        return null
    }

    fun clearStepRefs() {
        map = null; buildingTerrain = null; collisionMap = null; spatialIndex = null; units = null; soa = null
        canEjectInside = null; canDisplace = null; onRelocated = null; fac = null; facCells = emptySet()
        liveBuildingsBuf.clear(); insideBuf.clear(); peersBuf.clear(); newBlockersBuf.clear()
        waveBuf.clear(); discoveredBuf.clear(); bNeighborsBuf.clear()
        clearWaveSet(); clearPlanned(); displacedUnslotted.clear()
    }
}

private class UnitProbeContext(
    val u: MutableUnit,
    val uLayer: ContactLayer,
    val movement: MovementProfile,
    val shape: MovementCollisionShape,
    val br: Double,
    val peerScanR: Double,
    val dist: Double,
    val overlapsFac: Boolean,
    val baseDirX: Double,
    val baseDirY: Double,
    val ordinaryGrid: HullTerrainGrid,
    val uOverlappedCells: Set<Pair<Int, Int>>,
    val uFullLeavingGrid: HullTerrainGrid,
    val cachedCenterGrid: HullTerrainGrid?,
    val uRect: RectangularTerrain?,
    val uCircle: CircularTerrain?,
)

internal fun canCentrifugalSweepTo(
    shape: MovementCollisionShape,
    start: Position,
    end: Position,
    heading: Double,
    grid: HullTerrainGrid,
    rectOverride: RectangularTerrain? = null,
    circleOverride: CircularTerrain? = null,
): Boolean {
    if (!UnitContact.poseFits(shape, end, heading, grid)) return false
    return when (shape) {
        is MovementCollisionShape.Circle -> {
            if (shape.radius > 0.0) (circleOverride ?: CircularTerrain(shape.radius)).canReach(grid, start, end)
            else {
                val endCol = MapBounds.cell(end.x, grid.tileWidth, grid.columns)
                val endRow = MapBounds.cell(end.y, grid.tileHeight, grid.rows)
                !grid.isCellBlocked(endCol, endRow) && !grid.anyBlockedPrim(
                    minOf(start.x, end.x), maxOf(start.x, end.x), minOf(start.y, end.y), maxOf(start.y, end.y),
                ) { col, row ->
                    PlanningSegmentClearance.entersCellExact(
                        start, end, col, row, grid.tileWidth, grid.tileHeight, col == grid.columns - 1, row == grid.rows - 1,
                    )
                }
            }
        }
        is MovementCollisionShape.Rectangle -> (rectOverride ?: RectangularTerrain(shape, heading)).canReach(grid, start, end)
    }
}

/**
 * Zero-allocation radial centrifugal factory-interior & doorway ejection engine (`ENG-P029-002`).
 *
 * Releases only currently overlapped building cells ($S_{\text{overlap}}$) so terrain, map borders,
 * and unoverlapped adjacent buildings remain strictly solid, while pushing displaceable doorway
 * blockers outward up to [MAX_CENTRIFUGAL_EJECT_WAVE] and backing off deterministically only when
 * blocked by `> 6` layers of stationary doorway congestion (`<= 6` layers retain 100% immediate push).
 */
internal object FactoryCentrifugalEjector {
    private val scratchPool: ThreadLocal<EjectionScratch> = ThreadLocal.withInitial { EjectionScratch() }

    @Suppress("LongParameterList")
    fun apply(
        map: MapDefinition,
        buildingTerrain: BuildingTerrain?,
        spatialIndex: WorldSpatialIndex,
        orderedUnits: Collection<MutableUnit>,
        units: Map<String, MutableUnit>,
        delta: Double,
        stepIndex: Long = 0L,
        canEjectInside: (MutableUnit) -> Boolean,
        canDisplace: (MutableUnit) -> Boolean,
        onRelocated: (MutableUnit) -> Unit,
    ) {
        if (delta <= 0.0 || buildingTerrain == null) return
        val scratch = scratchPool.get()
        val soa = if (spatialIndex.frozenValid) spatialIndex.soa else null
        scratch.beginStep((soa?.count ?: units.size) + 8)
        scratch.map = map; scratch.buildingTerrain = buildingTerrain; scratch.collisionMap = buildingTerrain.collisionMap
        scratch.spatialIndex = spatialIndex; scratch.units = units; scratch.soa = soa
        scratch.delta = delta; scratch.maxStepCap = minOf(map.tileWidth, map.tileHeight) * 0.45; scratch.stepIndex = stepIndex
        scratch.canEjectInside = canEjectInside; scratch.canDisplace = canDisplace; scratch.onRelocated = onRelocated
        try {
            val liveBuildings = scratch.liveBuildingsBuf
            liveBuildings.clear()
            for (unit in orderedUnits) {
                if (unit.alive && !unit.reclaimed && unit.carriedBy == null && unit.definition.building != null) {
                    liveBuildings.add(unit)
                }
            }
            for (fi in 0 until liveBuildings.size) ejectSingleFactory(scratch, liveBuildings[fi])
        } finally {
            scratch.clearStepRefs()
        }
    }

    private fun ejectSingleFactory(scratch: EjectionScratch, fac: MutableUnit) {
        val map = checkNotNull(scratch.map)
        val buildingTerrain = checkNotNull(scratch.buildingTerrain)
        val spatialIndex = checkNotNull(scratch.spatialIndex)
        val building = fac.definition.building ?: return
        val production = fac.definition.production ?: return
        // A conversion or relocation can precede the terrain rebuild in this same step.
        val entry = buildingTerrain.liveEntries.firstOrNull {
            it.objectId == (fac.objectId ?: -1L) && it.xBits == fac.position.x.toRawBits() &&
                it.yBits == fac.position.y.toRawBits() && it.footprintRef == building.footprint && it.anchorRef == building.anchor
        }
        val facCells = entry?.footprint ?: buildingTerrain.footprintCells(map, fac.position, building.footprint, building.anchor)
        if (facCells.isEmpty()) return

        var minC = Int.MAX_VALUE; var maxC = Int.MIN_VALUE; var minR = Int.MAX_VALUE; var maxR = Int.MIN_VALUE
        for ((c, r) in facCells) {
            if (c < minC) minC = c; if (c > maxC) maxC = c; if (r < minR) minR = r; if (r > maxR) maxR = r
        }
        val west = minC.toDouble() * map.tileWidth; val east = (maxC + 1.0) * map.tileWidth
        val north = minR.toDouble() * map.tileHeight; val south = (maxR + 1.0) * map.tileHeight
        val cx = (west + east) * 0.5; val cy = (north + south) * 0.5
        val halfDiag = hypot((east - west) * 0.5, (south - north) * 0.5)

        scratch.fac = fac; scratch.facCells = facCells
        scratch.isNativeSea = production.exitProfile == FactoryExitProfile.NATIVE_SEA
        scratch.west = west; scratch.east = east; scratch.north = north; scratch.south = south
        scratch.cx = cx; scratch.cy = cy; scratch.halfDiag = halfDiag
        scratch.facDoorOverflowBlocked = false

        val trapped = scratch.insideBuf
        trapped.clear()
        val apronMargin = 64.0
        spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.SURFACE, west - apronMargin, east + apronMargin, north - apronMargin, south + apronMargin,
        ) { candidate ->
            if (isApronCandidateForFactory(candidate, fac, west, east, north, south, cx, cy, halfDiag)) trapped.add(candidate)
            false
        }
        if (trapped.isEmpty()) return
        var statApron = 0
        for (ti in 0 until trapped.size) {
            val cand = trapped[ti]
            if (!cand.factoryExitPhasing && abs(cand.speed) <= 0.15) statApron++
        }
        scratch.stationaryApronCount = statApron
        if (trapped.size > 1) trapped.sortBy { it.updateKey }
        for (ti in 0 until trapped.size) ejectTrappedUnit(scratch, trapped[ti])
    }

    @Suppress("LongParameterList")
    private fun isApronCandidateForFactory(
        candidate: MutableUnit, fac: MutableUnit,
        west: Double, east: Double, north: Double, south: Double, cx: Double, cy: Double, halfDiag: Double,
    ): Boolean {
        if (candidate === fac || !candidate.alive || candidate.reclaimed) return false
        if (candidate.carriedBy != null || candidate.attachment != null || candidate.definition.building != null) return false
        if (candidate.birthRemaining != 0f || candidate.productionOrigin?.producerId != fac.unitId) return false
        val mt = UnitLocomotion.movement(candidate).type
        if (mt == MovementType.AIR || mt == MovementType.NONE) return false
        val shape = candidate.definition.movementCollision
        val br = shape.boundingRadius
        val ux = candidate.position.x; val uy = candidate.position.y
        val overlapsFac = ux + br >= west && ux - br <= east && uy + br >= north && uy - br <= south &&
            CapsuleGeometry.overlapsAxisAlignedRect(shape, candidate.position, candidate.heading, west, east, north, south)
        return overlapsFac || hypot(ux - cx, uy - cy) <= halfDiag + br + 44.0
    }

    private fun ejectTrappedUnit(scratch: EjectionScratch, u: MutableUnit) {
        val map = checkNotNull(scratch.map); val buildingTerrain = checkNotNull(scratch.buildingTerrain)
        val collisionMap = checkNotNull(scratch.collisionMap); val spatialIndex = checkNotNull(scratch.spatialIndex)
        val units = checkNotNull(scratch.units); val soa = scratch.soa
        val movement = UnitLocomotion.movement(u)
        val uLayer = UnitContact.layer(u) ?: return
        val shape = u.definition.movementCollision; val br = shape.boundingRadius
        val maxSpeed = UnitLocomotion.effectiveMaximumSpeed(u, movement)
        if (maxSpeed <= 0.0) return

        val overlapsFac = CapsuleGeometry.overlapsAxisAlignedRect(shape, u.position, u.heading, scratch.west, scratch.east, scratch.north, scratch.south)
        if (scratch.isNativeSea && (overlapsFac || !u.centrifugalEjecting)) return
        val uSlot = if (soa != null) spatialIndex.navSlotOf(u.unitId) else -1
        val minProgressEps = minOf(0.05, maxSpeed * movement.moveAccelerationSpeed * scratch.delta * 0.5).coerceAtLeast(1e-4)
        val zeroStepProgress = soa != null && uSlot >= 0 &&
            hypot(u.position.x - soa.posX[uSlot], u.position.y - soa.posY[uSlot]) <= minProgressEps
        val activeFanExit = u.factoryExitPhasing && u.moveTarget != null &&
            u.landingMember?.group?.noParkingCorridor != null &&
            u.originMoveId?.startsWith("production-exit:") == true
        val blockedInside = overlapsFac && (u.ejectSaturationStreak > 0 || (u.moveTarget != null && zeroStepProgress))
        if (u.factoryExitPhasing && overlapsFac && u.moveTarget != null &&
            (activeFanExit || !blockedInside) &&
            u.stalledRouteTicks < 2L && u.terrainCorrectionTime < 2.0
        ) return
        if (!overlapsFac && u.phasingFriendlyClearance) {
            u.centrifugalEjecting = false
            u.ejectSaturationStreak = 0
            return
        }
        if (!overlapsFac && u.moveTarget == null && scratch.stationaryApronCount > MAX_CENTRIFUGAL_EJECT_WAVE) {
            u.centrifugalEjecting = false
            u.ejectSaturationStreak = 0
            return
        }
        if (!overlapsFac && !u.centrifugalEjecting &&
            u.stalledRouteTicks < 2L && u.hardContactLimitedTicks < 2L
        ) return
        val allowed = if (overlapsFac) checkNotNull(scratch.canEjectInside)(u) else checkNotNull(scratch.canDisplace)(u)
        if (!allowed) return

        if (overlapsFac && scratch.facDoorOverflowBlocked) {
            u.ejectSaturationStreak = u.ejectSaturationStreak + 1
            return
        }
        val backoffPeriod = if (u.ejectSaturationStreak >= 6) 16L else 8L
        if ((overlapsFac || u.centrifugalEjecting) && u.ejectSaturationStreak >= CENTRIFUGAL_SATURATION_THRESHOLD &&
            (scratch.stepIndex % backoffPeriod) != 0L
        ) return

        val rx = u.position.x - scratch.cx; val ry = u.position.y - scratch.cy; val dist = hypot(rx, ry)
        val peerScanR = br + 48.0
        collectOverlappingPeers(scratch, u, uLayer, shape, br, peerScanR, dist, overlapsFac)
        val peers = scratch.peersBuf
        val overlapsPeer = peers.isNotEmpty()
        if (!overlapsFac && !overlapsPeer) {
            u.centrifugalEjecting = false
            u.ejectSaturationStreak = 0
            return
        }

        // Preserve WorldProductionTest / FactoryExitTest lone-stopped-at-birth contract (`phasingCenterInBuilding == true`),
        // while mandatorily ejecting doorway-arrived units whose center already exited (`!u.phasingCenterInBuilding && u.moveTarget == null`).
        val stalledInside = overlapsFac && (
            (u.moveTarget == null && !u.phasingCenterInBuilding) || u.centrifugalEjecting || blockedInside ||
                u.terrainCorrectionTime >= 2.0 || u.stalledRouteTicks >= 2L || u.hardContactLimitedTicks >= 2L
            )
        if (!overlapsPeer && !stalledInside) return
        if (overlapsFac && !u.centrifugalEjecting && u.moveTarget != null && abs(u.speed) > maxSpeed * 0.35 &&
            u.stalledRouteTicks == 0L && u.hardContactLimitedTicks == 0L && u.terrainCorrectionTime == 0.0
        ) return

        if (scratch.neighborhoodMoved) u.ejectSaturationStreak = 0
        val inBackoffProbe = u.ejectSaturationStreak >= CENTRIFUGAL_SATURATION_THRESHOLD
        val escapeR = maxOf(1.0, scratch.halfDiag + br)
        val normDist = (dist / escapeR).coerceIn(0.0, 1.0)
        val centerProximity = (1.0 - normDist) * (1.0 - normDist)
        val rawPushDist = if (overlapsFac) maxSpeed * (0.40 + 1.40 * centerProximity) * scratch.delta else maxSpeed * 0.75 * scratch.delta
        val pushDist = minOf(rawPushDist, scratch.maxStepCap)
        val (baseDirX, baseDirY) = computeOutwardDirection(u, peers, rx, ry, dist, overlapsFac)

        val ordinaryGrid = HullTerrainGrid.authoritative(collisionMap, movement.type)
        val uTouchesAnyBuilding = overlapsFac || BuildingOverlapEscape.touchesAnyBuildingTile(u.position, br, map, buildingTerrain)
        val uOverlappedCells = if (uTouchesAnyBuilding) {
            BuildingOverlapEscape.overlappedBuildingCells(
                map, buildingTerrain, spatialIndex, units, u, shape, liveBuildingsOverride = scratch.liveBuildingsBuf,
            )
        } else emptySet()
        val uFullLeavingGrid = if (uOverlappedCells.isEmpty()) ordinaryGrid
        else BuildingOverlapEscape.leavingGrid(collisionMap, map, movement.type, uOverlappedCells, ordinaryGrid) ?: ordinaryGrid
        val uCenterInFac = u.phasingCenterInBuilding &&
            u.position.x in scratch.west..scratch.east && u.position.y in scratch.north..scratch.south
        val cachedCenterGrid = if (uCenterInFac && scratch.facCells.containsAll(uOverlappedCells)) uFullLeavingGrid else null
        val probeCtx = UnitProbeContext(
            u, uLayer, movement, shape, br, peerScanR, dist, overlapsFac, baseDirX, baseDirY,
            ordinaryGrid, uOverlappedCells, uFullLeavingGrid, cachedCenterGrid,
            (shape as? MovementCollisionShape.Rectangle)?.let { RectangularTerrain(it, u.heading) },
            (shape as? MovementCollisionShape.Circle)?.takeIf { it.radius > 0.0 }?.let { CircularTerrain(it.radius) },
        )

        scratch.hitDisplacedThisTick = false
        scratch.hitWaveDepthOverflow = false
        scratch.peerBlockedMask = 0
        val maxScaleIdx = if (inBackoffProbe) 0 else CENTRIFUGAL_STEP_SCALES.lastIndex
        val maxAngleCount = if (inBackoffProbe) 1 else CENTRIFUGAL_PROBE_ANGLES.size
        var applied = false
        for (scaleIdx in 0..maxScaleIdx) {
            val stepLen = pushDist * CENTRIFUGAL_STEP_SCALES[scaleIdx]
            if (stepLen <= 1e-6) continue
            for (rotIdx in 0 until maxAngleCount) {
                if (scaleIdx > 0 && (scratch.peerBlockedMask and (1 shl rotIdx)) != 0) continue
                if (CentrifugalWavePlanner.tryProbeAngle(scratch, probeCtx, stepLen, rotIdx)) {
                    applied = true
                    break
                }
            }
            if (applied) break
        }
        if (!applied) {
            if ((overlapsFac || u.centrifugalEjecting) && scratch.hitWaveDepthOverflow && !scratch.hitDisplacedThisTick && !scratch.neighborhoodMoved) {
                u.ejectSaturationStreak = u.ejectSaturationStreak + 1
                if (overlapsFac && u.ejectSaturationStreak >= CENTRIFUGAL_SATURATION_THRESHOLD) {
                    scratch.facDoorOverflowBlocked = true
                }
            } else if (scratch.hitDisplacedThisTick || scratch.neighborhoodMoved) {
                u.ejectSaturationStreak = 0
            }
        }
    }

    @Suppress("LongParameterList")
    private fun collectOverlappingPeers(
        scratch: EjectionScratch, u: MutableUnit, uLayer: ContactLayer,
        shape: MovementCollisionShape, br: Double, peerScanR: Double, dist: Double, overlapsFac: Boolean,
    ) {
        val spatialIndex = checkNotNull(scratch.spatialIndex)
        val fac = checkNotNull(scratch.fac)
        val soa = scratch.soa
        scratch.peersBuf.clear()
        scratch.neighborhoodMoved = false
        spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.fromContact(uLayer),
            u.position.x - peerScanR, u.position.x + peerScanR,
            u.position.y - peerScanR, u.position.y + peerScanR,
        ) { other ->
            inspectNearbyPeerForOverlap(scratch, spatialIndex, soa, fac, u, uLayer, shape, br, dist, overlapsFac, other)
            false
        }
    }

    @Suppress("LongParameterList")
    private fun inspectNearbyPeerForOverlap(
        scratch: EjectionScratch, spatialIndex: WorldSpatialIndex, soa: NavStepSoA?, fac: MutableUnit,
        u: MutableUnit, uLayer: ContactLayer, shape: MovementCollisionShape, br: Double, dist: Double,
        overlapsFac: Boolean, other: MutableUnit,
    ) {
        if (other === u || !other.alive || other.reclaimed) return
        if (other.carriedBy != null || other.attachment != null || other.definition.building != null) return
        if (other.birthRemaining != 0f || UnitContact.layer(other) != uLayer) return
        val otherShape = other.definition.movementCollision
        val otherBr = otherShape.boundingRadius
        val odx = other.position.x - u.position.x; val ody = other.position.y - u.position.y
        val pairDistSq = odx * odx + ody * ody
        val wakeReach = br + otherBr + 20.0
        if (pairDistSq > wakeReach * wakeReach) return

        val sameInnerPhasing = other.factoryExitPhasing && other.phasingCenterInBuilding && other.productionOrigin?.producerId == fac.unitId
        if (!scratch.neighborhoodMoved && !sameInnerPhasing) {
            val otherDist = hypot(other.position.x - scratch.cx, other.position.y - scratch.cy)
            if (otherDist > dist + 2.0) {
                val movedOutward = if (soa != null) {
                    val oSlot = spatialIndex.navSlotOf(other.unitId)
                    oSlot >= 0 && (otherDist - hypot(soa.posX[oSlot] - scratch.cx, soa.posY[oSlot] - scratch.cy)) > 0.45
                } else other.moveTarget != null && abs(other.speed) > 0.45
                if (movedOutward) scratch.neighborhoodMoved = true
            }
        }
        val sumR = br + otherBr
        if (pairDistSq > sumR * sumR) return
        val crossFacApronPeer = !other.phasingCenterInBuilding &&
            other.productionOrigin?.producerId != null &&
            other.productionOrigin?.producerId != fac.unitId
        if (!overlapsFac && other.factoryExitPhasing && !crossFacApronPeer) return
        val useFullHull = overlapsFac || u.factoryExitPhasing || scratch.stationaryApronCount <= MAX_CENTRIFUGAL_EJECT_WAVE
        val forceStrict = spatialIndex.forceStrictHardHull
        val checkOwn = if (useFullHull) shape else u.definition.pairHardCoreShape(other.definition, forceStrict)
        val checkOther = if (useFullHull) otherShape else other.definition.pairHardCoreShape(u.definition, forceStrict)
        if (UnitContact.posesOverlap(checkOwn, u.position, u.heading, checkOther, other.position, other.heading)) {
            scratch.peersBuf.add(other)
        }
    }

    private fun computeOutwardDirection(
        u: MutableUnit, peers: ArrayList<MutableUnit>, rx: Double, ry: Double, dist: Double, overlapsFac: Boolean,
    ): Pair<Double, Double> {
        var repX = 0.0; var repY = 0.0
        if (peers.isNotEmpty()) {
            if (peers.size > 1) peers.sortBy { it.updateKey }
            for (pi in 0 until peers.size) {
                val other = peers[pi]
                val dx = u.position.x - other.position.x; val dy = u.position.y - other.position.y
                val d = hypot(dx, dy)
                if (d > 1e-6) { repX += dx / d; repY += dy / d }
            }
        }
        val unitSeed = u.unitId.hashCode() and Int.MAX_VALUE
        if (!overlapsFac) {
            val rLen = hypot(repX, repY)
            if (rLen > 1e-6) {
                var ox = repX / rLen; var oy = repY / rLen
                if (dist > 1e-6) {
                    val outX = rx / dist; val outY = ry / dist
                    val inwardDot = ox * outX + oy * outY
                    if (inwardDot < 0.0) {
                        ox = ox - inwardDot * outX + outX * 0.15
                        oy = oy - inwardDot * outY + outY * 0.15
                        val bLen = hypot(ox, oy)
                        if (bLen > 1e-6) { ox /= bLen; oy /= bLen }
                        else { val a = CENTRIFUGAL_FAN_ANGLES[unitSeed % CENTRIFUGAL_FAN_ANGLES.size]; ox = sin(a); oy = cos(a) }
                    }
                }
                return ox to oy
            }
            if (dist > 1e-6) return (rx / dist) to (ry / dist)
            val a = CENTRIFUGAL_FAN_ANGLES[unitSeed % CENTRIFUGAL_FAN_ANGLES.size]
            return sin(a) to cos(a)
        }
        if (dist < 8.0) {
            val a = CENTRIFUGAL_FAN_ANGLES[unitSeed % CENTRIFUGAL_FAN_ANGLES.size]
            return sin(a) to cos(a)
        }
        var vx = rx / dist; var vy = ry / dist + 0.25
        if (peers.isNotEmpty()) {
            val rLen = hypot(repX, repY)
            if (rLen > 1e-6) { vx += (repX / rLen) * 0.65; vy += (repY / rLen) * 0.65 }
            else {
                val jitter = if ((unitSeed and 1) == 0) 0.22 else -0.22
                val c = cos(jitter); val s = sin(jitter)
                val nx = vx * c - vy * s; val ny = vx * s + vy * c
                vx = nx; vy = ny
            }
        }
        val vLen = hypot(vx, vy).coerceAtLeast(1e-6)
        return (vx / vLen) to (vy / vLen)
    }
}

private object CentrifugalWavePlanner {
    fun tryProbeAngle(scratch: EjectionScratch, probe: UnitProbeContext, stepLen: Double, rotIdx: Int): Boolean {
        val map = checkNotNull(scratch.map); val buildingTerrain = checkNotNull(scratch.buildingTerrain)
        val collisionMap = checkNotNull(scratch.collisionMap); val spatialIndex = checkNotNull(scratch.spatialIndex)
        val units = checkNotNull(scratch.units); val u = probe.u

        val rot = CENTRIFUGAL_PROBE_ANGLES[rotIdx]
        val cr = cos(rot); val sr = sin(rot)
        val ax = probe.baseDirX * cr - probe.baseDirY * sr
        val ay = probe.baseDirX * sr + probe.baseDirY * cr
        val cand = Position(u.position.x + ax * stepLen, u.position.y + ay * stepLen)
        val candDist = hypot(cand.x - scratch.cx, cand.y - scratch.cy)
        if (probe.overlapsFac && probe.dist >= 8.0 && rot != 0.0 && candDist < probe.dist - 0.5) return false
        if (probe.overlapsFac && scratch.hitWaveDepthOverflow && ay < 0.25 && cand.y < scratch.south + probe.br * 0.5) return false
        if (!MapBounds.containsHull(map, cand, u.heading, probe.shape)) return false
        if (!probe.overlapsFac &&
            CapsuleGeometry.overlapsAxisAlignedRect(probe.shape, cand, u.heading, scratch.west, scratch.east, scratch.north, scratch.south)
        ) return false

        val leavingGrid = when {
            probe.uOverlappedCells.isEmpty() -> probe.ordinaryGrid
            probe.cachedCenterGrid != null -> probe.cachedCenterGrid
            else -> {
                val departing = BuildingOverlapEscape.departingOverlappedBuildingCells(
                    map, buildingTerrain, spatialIndex, units, u, cand, probe.shape,
                    requireExitOrderForSea = false, liveBuildingsOverride = scratch.liveBuildingsBuf,
                )
                when {
                    departing.isEmpty() -> probe.ordinaryGrid
                    departing.size == probe.uOverlappedCells.size -> probe.uFullLeavingGrid
                    else -> BuildingOverlapEscape.leavingGrid(collisionMap, map, probe.movement.type, departing, probe.ordinaryGrid)
                        ?: probe.ordinaryGrid
                }
            }
        }
        if (!canCentrifugalSweepTo(probe.shape, u.position, cand, u.heading, leavingGrid, probe.uRect, probe.uCircle)) return false
        if (!UnitAttachments.containsAdjustedSlots(units, u, map, cand)) return false

        if (!collectCandidateBlockers(scratch, probe, cand, candDist)) {
            scratch.peerBlockedMask = scratch.peerBlockedMask or (1 shl rotIdx)
            return false
        }
        if (scratch.newBlockersBuf.isEmpty()) {
            commitPrimaryRelocation(scratch, u, cand)
            return true
        }
        if (!buildDisplaceableWave(scratch, probe, stepLen, ax, ay)) {
            scratch.peerBlockedMask = scratch.peerBlockedMask or (1 shl rotIdx)
            return false
        }
        val wave = scratch.waveBuf
        if (wave.size > 1) {
            wave.sortWith(
                compareByDescending<MutableUnit> { hypot(it.position.x - scratch.cx, it.position.y - scratch.cy) }
                    .thenBy { it.updateKey },
            )
        }
        if (!planWavePositions(scratch, probe, cand, stepLen, ax, ay)) {
            scratch.peerBlockedMask = scratch.peerBlockedMask or (1 shl rotIdx)
            return false
        }
        commitWaveRelocations(scratch, u, cand)
        return true
    }

    private fun collectCandidateBlockers(scratch: EjectionScratch, probe: UnitProbeContext, cand: Position, candDist: Double): Boolean {
        val spatialIndex = checkNotNull(scratch.spatialIndex)
        val fac = checkNotNull(scratch.fac)
        val canDisplace = checkNotNull(scratch.canDisplace)
        val newBlockers = scratch.newBlockersBuf
        newBlockers.clear()
        var blockedByNonDisplaceable = false
        spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.fromContact(probe.uLayer),
            cand.x - probe.peerScanR, cand.x + probe.peerScanR,
            cand.y - probe.peerScanR, cand.y + probe.peerScanR,
        ) { other ->
            val outcome = classifyCandidateOverlap(scratch, spatialIndex, fac, canDisplace, probe, cand, candDist, other)
            if (outcome == -1) { blockedByNonDisplaceable = true; return@forEachInBoundsUnordered true }
            if (outcome == 1) newBlockers.add(other)
            false
        }
        return !blockedByNonDisplaceable
    }

    @Suppress("LongParameterList")
    private fun classifyCandidateOverlap(
        scratch: EjectionScratch, spatialIndex: WorldSpatialIndex, fac: MutableUnit, canDisplace: (MutableUnit) -> Boolean,
        probe: UnitProbeContext, cand: Position, candDist: Double, other: MutableUnit,
    ): Int {
        val u = probe.u
        val sameOrNoProd = other.productionOrigin?.producerId == null || other.productionOrigin?.producerId == fac.unitId
        val ignoreOtherPhasing = other.factoryExitPhasing && (
            other.phasingCenterInBuilding || (sameOrNoProd && (!probe.overlapsFac || other.moveTarget != null))
            )
        if (other === u || !other.alive || other.reclaimed || ignoreOtherPhasing) return 0
        if (other.carriedBy != null || other.attachment != null || other.definition.building != null) return 0
        if (UnitContact.layer(other) != probe.uLayer) return 0

        val oShape = other.definition.movementCollision
        val sumR = probe.br + oShape.boundingRadius
        val cdx = cand.x - other.position.x; val cdy = cand.y - other.position.y
        if (cdx * cdx + cdy * cdy > sumR * sumR) return 0
        if (!UnitContact.posesOverlap(probe.shape, cand, u.heading, oShape, other.position, other.heading)) return 0

        val wasAlreadyOverlapping = UnitContact.posesOverlap(probe.shape, u.position, u.heading, oShape, other.position, other.heading)
        if (!wasAlreadyOverlapping) {
            val otherDisp = scratch.isDisplaced(spatialIndex, other)
            if (otherDisp) scratch.hitDisplacedThisTick = true
            return if (otherDisp || !canDisplace(other)) -1 else 1
        }
        val otherInsideSameFac = other.productionOrigin?.producerId == fac.unitId &&
            CapsuleGeometry.overlapsAxisAlignedRect(oShape, other.position, other.heading, scratch.west, scratch.east, scratch.north, scratch.south)
        val prevPeerDist = hypot(u.position.x - other.position.x, u.position.y - other.position.y)
        val nextPeerDist = hypot(cdx, cdy)
        if (!probe.overlapsFac) {
            val otherDist = hypot(other.position.x - scratch.cx, other.position.y - scratch.cy)
            val otherDisp = scratch.isDisplaced(spatialIndex, other)
            if (otherDisp) scratch.hitDisplacedThisTick = true
            return when {
                otherDist >= probe.dist - 1.0 && !otherDisp && canDisplace(other) -> 1
                nextPeerDist <= prevPeerDist + 1e-6 -> -1
                else -> 0
            }
        }
        if (!otherInsideSameFac) {
            val otherDisp = scratch.isDisplaced(spatialIndex, other)
            if (otherDisp) scratch.hitDisplacedThisTick = true
            return if (otherDisp || !canDisplace(other)) -1 else 1
        }
        return if (candDist < probe.dist - 1e-6 || nextPeerDist < prevPeerDist - 1e-6) -1 else 0
    }

    private fun buildDisplaceableWave(
        scratch: EjectionScratch, probe: UnitProbeContext, stepLen: Double, ax: Double, ay: Double,
    ): Boolean {
        val spatialIndex = checkNotNull(scratch.spatialIndex)
        val canDisplace = checkNotNull(scratch.canDisplace)
        val wave = scratch.waveBuf
        wave.clear(); scratch.clearWaveSet(); scratch.addToWaveSet(probe.u)
        val newBlockers = scratch.newBlockersBuf
        if (newBlockers.size > 1) newBlockers.sortBy { it.updateKey }
        for (bi in 0 until newBlockers.size) {
            val b = newBlockers[bi]
            if (!scratch.inWaveSet(b)) {
                if (wave.size >= MAX_CENTRIFUGAL_EJECT_WAVE) {
                    scratch.hitWaveDepthOverflow = true
                    return false
                }
                scratch.addToWaveSet(b); wave.add(b)
            }
        }
        var waveCursor = 0
        while (waveCursor < wave.size) {
            val cur = wave[waveCursor++]
            if (!expandWaveMember(scratch, spatialIndex, canDisplace, probe.uLayer, cur, stepLen, ax, ay)) return false
        }
        return true
    }

    @Suppress("LongParameterList")
    private fun expandWaveMember(
        scratch: EjectionScratch, spatialIndex: WorldSpatialIndex, canDisplace: (MutableUnit) -> Boolean,
        uLayer: ContactLayer, cur: MutableUnit, stepLen: Double, ax: Double, ay: Double,
    ): Boolean {
        val curMove = UnitLocomotion.movement(cur)
        val curShape = cur.definition.movementCollision; val curBr = curShape.boundingRadius
        val curMaxSpd = UnitLocomotion.effectiveMaximumSpeed(cur, curMove)
        if (curMaxSpd <= 0.0) return false
        val curStep = minOf(stepLen * 1.20, curMaxSpd * 1.40 * scratch.delta, scratch.maxStepCap)
        val crx = cur.position.x - scratch.cx; val cry = cur.position.y - scratch.cy; val cd = hypot(crx, cry)
        val cDirX = if (cd > 1e-6) crx / cd else ax; val cDirY = if (cd > 1e-6) cry / cd else ay
        val probePos = Position(cur.position.x + cDirX * curStep, cur.position.y + cDirY * curStep)
        val cScan = curBr + 48.0
        val discovered = scratch.discoveredBuf
        discovered.clear()
        var waveBlocked = false
        spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.fromContact(uLayer), probePos.x - cScan, probePos.x + cScan, probePos.y - cScan, probePos.y + cScan,
        ) { nextPeer ->
            val ignoreNextPhasing = nextPeer.factoryExitPhasing && (nextPeer.phasingCenterInBuilding || nextPeer.moveTarget != null)
            if (!scratch.inWaveSet(nextPeer) && nextPeer.alive && !nextPeer.reclaimed &&
                nextPeer.carriedBy == null && nextPeer.attachment == null &&
                nextPeer.definition.building == null && !ignoreNextPhasing && UnitContact.layer(nextPeer) == uLayer
            ) {
                val npShape = nextPeer.definition.movementCollision
                val sumR = curBr + npShape.boundingRadius
                val pdx = probePos.x - nextPeer.position.x; val pdy = probePos.y - nextPeer.position.y
                if (pdx * pdx + pdy * pdy <= sumR * sumR &&
                    UnitContact.posesOverlap(curShape, probePos, cur.heading, npShape, nextPeer.position, nextPeer.heading)
                ) {
                    val alreadyOverlapping = UnitContact.posesOverlap(curShape, cur.position, cur.heading, npShape, nextPeer.position, nextPeer.heading)
                    val prevD = if (alreadyOverlapping) hypot(cur.position.x - nextPeer.position.x, cur.position.y - nextPeer.position.y) else 0.0
                    val nextD = if (alreadyOverlapping) hypot(pdx, pdy) else -1.0
                    if (!alreadyOverlapping || nextD < prevD - 1e-6) {
                        val nextDisp = scratch.isDisplaced(spatialIndex, nextPeer)
                        if (nextDisp) scratch.hitDisplacedThisTick = true
                        if (nextDisp || !canDisplace(nextPeer)) { waveBlocked = true; return@forEachInBoundsUnordered true }
                        discovered.add(nextPeer)
                    }
                }
            }
            false
        }
        if (waveBlocked) return false
        if (discovered.size > 1) discovered.sortBy { it.updateKey }
        val wave = scratch.waveBuf
        for (di in 0 until discovered.size) {
            val dPeer = discovered[di]
            if (!scratch.inWaveSet(dPeer)) {
                if (wave.size >= MAX_CENTRIFUGAL_EJECT_WAVE) {
                    scratch.hitWaveDepthOverflow = true
                    return false
                }
                scratch.addToWaveSet(dPeer); wave.add(dPeer)
            }
        }
        return true
    }

    private fun planWavePositions(
        scratch: EjectionScratch, probe: UnitProbeContext, cand: Position, stepLen: Double, ax: Double, ay: Double,
    ): Boolean {
        val wave = scratch.waveBuf
        scratch.clearPlanned()
        scratch.putPlanned(probe.u, cand)
        for (wi in 0 until wave.size) {
            val b = wave[wi]
            val chosenBPos = findBlockerCandidatePosition(scratch, probe, cand, b, stepLen, ax, ay) ?: return false
            scratch.putPlanned(b, chosenBPos)
        }
        return true
    }

    @Suppress("LongParameterList")
    private fun findBlockerCandidatePosition(
        scratch: EjectionScratch, probe: UnitProbeContext, cand: Position, b: MutableUnit, stepLen: Double, ax: Double, ay: Double,
    ): Position? {
        val map = checkNotNull(scratch.map); val buildingTerrain = checkNotNull(scratch.buildingTerrain)
        val collisionMap = checkNotNull(scratch.collisionMap); val spatialIndex = checkNotNull(scratch.spatialIndex)
        val units = checkNotNull(scratch.units); val u = probe.u

        val bMove = UnitLocomotion.movement(b); val bShape = b.definition.movementCollision
        val bMaxSpd = UnitLocomotion.effectiveMaximumSpeed(b, bMove)
        if (bMaxSpd <= 0.0) return null
        val bStep = minOf(stepLen * 1.25, bMaxSpd * 1.45 * scratch.delta, scratch.maxStepCap)
        val brx = b.position.x - scratch.cx; val bry = b.position.y - scratch.cy; val bd = hypot(brx, bry)
        val bBaseX = if (bd > 1e-6) brx / bd else ax
        val bBaseY = if (bd > 1e-6) bry / bd else ay
        val bOrdGrid = HullTerrainGrid.authoritative(collisionMap, bMove.type)
        val bBr = bShape.boundingRadius
        val bTouchesBld = BuildingOverlapEscape.touchesAnyBuildingTile(b.position, bBr, map, buildingTerrain)
        val bOverlappedCells = if (bTouchesBld) {
            BuildingOverlapEscape.overlappedBuildingCells(
                map, buildingTerrain, spatialIndex, units, b, bShape, liveBuildingsOverride = scratch.liveBuildingsBuf,
            )
        } else emptySet()
        val bFullLeavingGrid = if (bOverlappedCells.isEmpty()) bOrdGrid
        else BuildingOverlapEscape.leavingGrid(collisionMap, map, bMove.type, bOverlappedCells, bOrdGrid) ?: bOrdGrid
        val bRect = (bShape as? MovementCollisionShape.Rectangle)?.let { RectangularTerrain(it, b.heading) }
        val bCircle = (bShape as? MovementCollisionShape.Circle)?.takeIf { it.radius > 0.0 }?.let { CircularTerrain(it.radius) }

        val bNeighbors = scratch.bNeighborsBuf
        bNeighbors.clear()
        val bScan = bBr + bStep + 32.0
        spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.fromContact(probe.uLayer), b.position.x - bScan, b.position.x + bScan, b.position.y - bScan, b.position.y + bScan,
        ) { third ->
            val ignoreThirdPhasing = third.factoryExitPhasing && (third.phasingCenterInBuilding || third.moveTarget != null)
            if (third !== u && third !== b && third.alive && !third.reclaimed &&
                third.carriedBy == null && third.attachment == null &&
                third.definition.building == null && !ignoreThirdPhasing && UnitContact.layer(third) == probe.uLayer
            ) {
                val thirdPos = scratch.plannedPositionOf(third) ?: third.position
                val reach = bBr + third.definition.movementCollision.boundingRadius + bStep + 2.0
                val tdx = thirdPos.x - b.position.x; val tdy = thirdPos.y - b.position.y
                if (tdx * tdx + tdy * tdy <= reach * reach) bNeighbors.add(third)
            }
            false
        }

        for (bRot in CENTRIFUGAL_BLOCKER_ANGLES) {
            val bc = cos(bRot); val bs = sin(bRot)
            val bax = bBaseX * bc - bBaseY * bs
            val bay = bBaseX * bs + bBaseY * bc
            val bCand = Position(b.position.x + bax * bStep, b.position.y + bay * bStep)
            if (isLegalBlockerCandidate(scratch, probe, cand, b, bMove, bShape, bBr, bCand, bOrdGrid, bOverlappedCells, bFullLeavingGrid, bRect, bCircle)) {
                return bCand
            }
        }
        return null
    }

    @Suppress("LongParameterList")
    private fun isLegalBlockerCandidate(
        scratch: EjectionScratch, probe: UnitProbeContext, cand: Position, b: MutableUnit, bMove: MovementProfile,
        bShape: MovementCollisionShape, bBr: Double, bCand: Position, bOrdGrid: HullTerrainGrid,
        bOverlappedCells: Set<Pair<Int, Int>>, bFullLeavingGrid: HullTerrainGrid,
        bRect: RectangularTerrain?, bCircle: CircularTerrain?,
    ): Boolean {
        val map = checkNotNull(scratch.map); val buildingTerrain = checkNotNull(scratch.buildingTerrain)
        val collisionMap = checkNotNull(scratch.collisionMap); val spatialIndex = checkNotNull(scratch.spatialIndex)
        val units = checkNotNull(scratch.units); val u = probe.u

        if (!MapBounds.containsHull(map, bCand, b.heading, bShape)) return false
        val bGrid = if (bOverlappedCells.isEmpty()) bOrdGrid else {
            val bDeparting = BuildingOverlapEscape.departingOverlappedBuildingCells(
                map, buildingTerrain, spatialIndex, units, b, bCand, bShape,
                requireExitOrderForSea = false, liveBuildingsOverride = scratch.liveBuildingsBuf,
            )
            val effBCells = if (bDeparting.isEmpty() && b.phasingCenterInBuilding) bOverlappedCells else bDeparting
            when {
                effBCells.isEmpty() -> bOrdGrid
                effBCells.size == bOverlappedCells.size -> bFullLeavingGrid
                else -> BuildingOverlapEscape.leavingGrid(collisionMap, map, bMove.type, effBCells, bOrdGrid) ?: bOrdGrid
            }
        }
        if (!canCentrifugalSweepTo(bShape, b.position, bCand, b.heading, bGrid, bRect, bCircle)) return false
        if (!UnitAttachments.containsAdjustedSlots(units, b, map, bCand)) return false
        if (UnitContact.posesOverlap(probe.shape, cand, u.heading, bShape, bCand, b.heading)) {
            if (!UnitContact.posesOverlap(probe.shape, u.position, u.heading, bShape, b.position, b.heading)) return false
            val prevDistUB = hypot(b.position.x - u.position.x, b.position.y - u.position.y)
            val nextDistUB = hypot(bCand.x - cand.x, bCand.y - cand.y)
            if (nextDistUB <= prevDistUB + 1e-6) return false
        }
        val bNeighbors = scratch.bNeighborsBuf
        for (ni in 0 until bNeighbors.size) {
            val third = bNeighbors[ni]
            val thirdShape = third.definition.movementCollision
            val thirdPos = scratch.plannedPositionOf(third) ?: third.position
            val sumR = bBr + thirdShape.boundingRadius
            val cdx = bCand.x - thirdPos.x; val cdy = bCand.y - thirdPos.y
            if (cdx * cdx + cdy * cdy <= sumR * sumR &&
                UnitContact.posesOverlap(bShape, bCand, b.heading, thirdShape, thirdPos, third.heading)
            ) {
                if (!UnitContact.posesOverlap(bShape, b.position, b.heading, thirdShape, third.position, third.heading)) return false
                val prevThirdDist = hypot(b.position.x - third.position.x, b.position.y - third.position.y)
                if (hypot(cdx, cdy) < prevThirdDist - 1e-6) return false
            }
        }
        for (pi in 1 until scratch.plannedCount) {
            val prevB = checkNotNull(scratch.plannedUnits[pi])
            val prevPos = checkNotNull(scratch.plannedPositions[pi])
            if (UnitContact.posesOverlap(bShape, bCand, b.heading, prevB.definition.movementCollision, prevPos, prevB.heading)) return false
        }
        return true
    }

    private fun commitWaveRelocations(scratch: EjectionScratch, u: MutableUnit, cand: Position) {
        val map = checkNotNull(scratch.map); val buildingTerrain = checkNotNull(scratch.buildingTerrain)
        val spatialIndex = checkNotNull(scratch.spatialIndex); val units = checkNotNull(scratch.units)
        val fac = checkNotNull(scratch.fac); val onRelocated = checkNotNull(scratch.onRelocated)
        for (pi in 1 until scratch.plannedCount) {
            val b = checkNotNull(scratch.plannedUnits[pi])
            val bPos = checkNotNull(scratch.plannedPositions[pi])
            b.position = bPos
            b.ejectSaturationStreak = 0
            b.softRelaxationClamped = false
            val bStillInFac = b.productionOrigin?.producerId == fac.unitId &&
                CapsuleGeometry.overlapsAxisAlignedRect(b.definition.movementCollision, bPos, b.heading, scratch.west, scratch.east, scratch.north, scratch.south)
            if (bStillInFac || b.factoryExitPhasing) b.centrifugalEjecting = true
            if (b.factoryExitPhasing) BuildingOverlapEscape.refreshFactoryExitPhasing(map, buildingTerrain, units, b, spatialIndex)
            scratch.markDisplaced(spatialIndex, b)
            onRelocated(b)
        }
        commitPrimaryRelocation(scratch, u, cand)
    }

    private fun commitPrimaryRelocation(scratch: EjectionScratch, u: MutableUnit, cand: Position) {
        val map = checkNotNull(scratch.map); val buildingTerrain = checkNotNull(scratch.buildingTerrain)
        val spatialIndex = checkNotNull(scratch.spatialIndex); val units = checkNotNull(scratch.units)
        val onRelocated = checkNotNull(scratch.onRelocated)
        u.position = cand
        u.centrifugalEjecting = true
        u.ejectSaturationStreak = 0
        u.softRelaxationClamped = false
        if (u.factoryExitPhasing) BuildingOverlapEscape.refreshFactoryExitPhasing(map, buildingTerrain, units, u, spatialIndex)
        if (u.nav.consecutiveContactRollbacks != 0 || u.nav.startFloorBackoffUntilStep != 0L) {
            u.nav = u.nav.copy(consecutiveContactRollbacks = 0, startFloorBackoffUntilStep = 0L)
        }
        onRelocated(u)
    }
}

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


internal fun TerminalLanding.hasPassableTerrainLos(
    terrain: PlanningTerrain,
    hullGrid: HullTerrainGrid,
    terrainShape: MovementCollisionShape?,
    from: Position,
    to: Position,
    heading: Double,
    terrainR: Double,
): Boolean = PlanningSegmentClearance.allowsHull(
    terrain = terrain,
    hullGrid = hullGrid,
    terrainHull = terrainShape,
    from = from,
    to = to,
    heading = heading,
    boundaryRadius = terrainR,
    terrainRadius = terrainR,
)

internal fun TerminalLanding.updateRadialProgressTicks(
    member: LandingMember,
    distMetric: Double,
    delta: Double,
): LandingMember {
    if (!member.bestDistToGoal.isFinite() || distMetric < member.bestDistToGoal - RADIAL_PROGRESS_EPS) {
        return member.copy(lowProgressTicks = 0L, bestDistToGoal = distMetric)
    }
    return if (delta > 0.0) member.copy(lowProgressTicks = member.lowProgressTicks + 1L) else member
}

internal fun TerminalLanding.probeFlank(
    host: UnitMovementHost,
    unit: MutableUnit,
    terrain: PlanningTerrain,
    hullGrid: HullTerrainGrid,
    mapW: Double,
    mapH: Double,
    boundR: Double,
    terrainShape: MovementCollisionShape?,
    terrainR: Double,
    hardR: Double,
    spatialLayer: SpatialLayer,
    goal: Position,
    distToGoal: Double,
    gdx: Double,
    gdy: Double,
    sign: Int,
    probeStep: Double,
    distDeltaCap: Double,
    inwardWeight: Double = 0.352,
    useHardCoreGap: Boolean = false,
): Pair<Position, Double>? {
    val tx = if (sign < 0) -gdy else gdy
    val ty = if (sign < 0) gdx else -gdx
    val tangWeight = sqrt(max(0.0, 1.0 - inwardWeight * inwardWeight))
    val rawX = tangWeight * tx + inwardWeight * gdx
    val rawY = tangWeight * ty + inwardWeight * gdy
    val norm = hypot(rawX, rawY)
    if (norm <= 1e-6) return null
    val fx = rawX / norm
    val fy = rawY / norm
    val probe = Position(unit.position.x + fx * probeStep, unit.position.y + fy * probeStep)
    val probeDist = hypot(goal.x - probe.x, goal.y - probe.y)
    if (probeDist > distToGoal + distDeltaCap) return null
    if (!MapBounds.contains(mapW, mapH, probe, boundR)) return null
    if (terrainShape != null) {
        if (!PlanningSegmentClearance.allowsClearance(terrain, unit.position, probe, terrainR)) return null
        if (!UnitContact.poseFits(terrainShape, probe, unit.heading, hullGrid)) return null
    }
    val queryR = hardR + 22.0
    var blocked = false
    host.spatialIndex.forEachInBoundsUnordered(
        spatialLayer,
        probe.x - queryR, probe.x + queryR,
        probe.y - queryR, probe.y + queryR,
        useBufferRadius = false,
    ) { other ->
        if (other === unit || !other.alive) return@forEachInBoundsUnordered false
        if (!host.knowsRouteOccupant(unit, other)) return@forEachInBoundsUnordered false
        val otherR = max(1.0, other.definition.movementCollision.boundingRadius)
        val stationaryOrPinned = other.moveTarget == null || abs(other.speed) <= 0.08 * max(0.2, UnitLocomotion.movement(other).moveSpeed)
        if (!stationaryOrPinned) return@forEachInBoundsUnordered false
        val forceStrict = host.spatialIndex.forceStrictHardHull
        val minGap = if (useHardCoreGap) {
            unit.definition.pairHardCoreShape(other.definition, forceStrict).boundingRadius +
                other.definition.pairHardCoreShape(unit.definition, forceStrict).boundingRadius + 0.75
        } else {
            hardR + otherR + 0.75
        }
        if (ScreenPlane.distanceSquared(probe, other.position) < minGap * minGap) {
            blocked = true
            return@forEachInBoundsUnordered true
        }
        false
    }
    if (blocked) return null
    val aimStep = max(26.0, hardR * 2.4)
    val aim = Position(unit.position.x + fx * aimStep, unit.position.y + fy * aimStep)
    return aim to probeDist
}

/**
 * Protects a cul-de-sac pocket mouth from premature corking while unparked teammates are still
 * actively filling the interior pocket below its estimated capacity (Stage A Rule 1).
 */
internal fun TerminalLanding.isPluggingFillingPocketMouth(
    host: UnitMovementHost,
    unit: MutableUnit,
    topology: PocketTopology,
    group: GroupMoveRequest,
    hardR: Double,
    spatialLayer: SpatialLayer,
): Boolean {
    if (!topology.isInMouthBand(unit.position)) return false
    val capacity = topology.estimatedInteriorCapacity(hardR)
    val searchR = max(topology.terrain.tileWidth, topology.terrain.tileHeight) * 12.0
    var interiorParked = 0
    var interiorMoving = 0
    var exteriorWaiting = false
    val ownSteps = topology.bfsStepsFromClick(unit.position)
    host.spatialIndex.forEachInBoundsUnordered(
        spatialLayer,
        topology.mouthCenter.x - searchR, topology.mouthCenter.x + searchR,
        topology.mouthCenter.y - searchR, topology.mouthCenter.y + searchR,
        useBufferRadius = false,
    ) { other ->
        if (other === unit || !other.alive) return@forEachInBoundsUnordered false
        val ol = other.landingMember ?: return@forEachInBoundsUnordered false
        if (ol.group !== group) return@forEachInBoundsUnordered false
        if (topology.isInteriorAt(other.position)) {
            if (ol.parked) interiorParked++
            else if (other.moveTarget != null && abs(other.speed) > 0.1) interiorMoving++
        } else if (!ol.parked && other.moveTarget != null) {
            val otherSteps = topology.bfsStepsFromClick(other.position)
            if (otherSteps > ownSteps) exteriorWaiting = true
        }
        false
    }
    return interiorMoving > 0 && interiorParked < capacity && exteriorWaiting
}

/**
 * Width- and geodesic-aware bottleneck throat detector (ENG-P017-007):
 * Uses [AuthorizedNavigationTerrain.clearanceRings] + wall-to-wall span checks to detect
 * 1-tile pinches, narrow 2-tile gates where two hulls cannot pass abreast, and 45-deg
 * diagonal chokepoints, and verifies upstream teammates using flow-field geodesic distance.
 */
internal fun TerminalLanding.isPluggingBottleneckThroat(
    host: UnitMovementHost,
    unit: MutableUnit,
    map: MapDefinition,
    terrain: PlanningTerrain,
    group: GroupMoveRequest,
    goal: Position,
    hardR: Double,
    maxGroupR: Double,
    ownGeoDist: Double,
    spatialLayer: SpatialLayer,
): Boolean {
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val minTile = min(tw, th)
    val twoHullWidth = max(4.0 * hardR, 2.0 * (hardR + maxGroupR))

    fun blocked(c: Int, r: Int): Boolean =
        c !in 0 until terrain.widthTiles || r !in 0 until terrain.heightTiles || terrain.isBlocked(c, r)

    fun isPinchCell(c: Int, r: Int): Boolean {
        if (c !in 0 until terrain.widthTiles || r !in 0 until terrain.heightTiles || terrain.isBlocked(c, r)) return false
        val rings = terrain.clearanceRings(c, r)
        // O(1) wide-open fast-reject via AuthorizedNavigationTerrain clearance rings
        if (rings >= 2 && (rings * 2.0 - 1.0) * minTile >= twoHullWidth) return false
        // 1. Axis-aligned horizontal pinch (walls left & right within < twoHullWidth)
        var left = 0
        var leftWall = false
        while (left < 3) {
            if (blocked(c - left - 1, r)) { leftWall = true; break }
            left++
        }
        var right = 0
        var rightWall = false
        while (right < 3) {
            if (blocked(c + right + 1, r)) { rightWall = true; break }
            right++
        }
        if (leftWall && rightWall && (left + 1 + right) * tw < twoHullWidth) return true

        // 2. Axis-aligned vertical pinch (walls up & down within < twoHullWidth)
        var up = 0
        var upWall = false
        while (up < 3) {
            if (blocked(c, r - up - 1)) { upWall = true; break }
            up++
        }
        var down = 0
        var downWall = false
        while (down < 3) {
            if (blocked(c, r + down + 1)) { downWall = true; break }
            down++
        }
        if (upWall && downWall && (up + 1 + down) * th < twoHullWidth) return true

        // 3. Diagonal 45-deg chokepoint (opposing diagonal walls within clearanceRings <= 1)
        if (rings <= 1 && ((blocked(c - 1, r - 1) && blocked(c + 1, r + 1)) ||
                (blocked(c - 1, r + 1) && blocked(c + 1, r - 1)))
        ) {
            return true
        }
        return false
    }

    fun cellCorksPinch(px: Double, py: Double): Boolean {
        val c = floor(px / tw).toInt().coerceIn(0, terrain.widthTiles - 1)
        val r = floor(py / th).toInt().coerceIn(0, terrain.heightTiles - 1)
        return isPinchCell(c, r) ||
            isPinchCell(c - 1, r) || isPinchCell(c + 1, r) ||
            isPinchCell(c, r - 1) || isPinchCell(c, r + 1)
    }

    val onOrCorkingPinch = cellCorksPinch(unit.position.x, unit.position.y) ||
        cellCorksPinch(unit.position.x - hardR, unit.position.y) ||
        cellCorksPinch(unit.position.x + hardR, unit.position.y) ||
        cellCorksPinch(unit.position.x, unit.position.y - hardR) ||
        cellCorksPinch(unit.position.x, unit.position.y + hardR)
    if (!onOrCorkingPinch) return false

    val searchR = max(map.tileWidth, map.tileHeight) * 4.5
    val nearby = host.spatialIndex.queryBounds(
        spatialLayer,
        unit.position.x - searchR, unit.position.x + searchR,
        unit.position.y - searchR, unit.position.y + searchR,
        useBufferRadius = false,
    )
    for (i in 0 until nearby.size) {
        val other = nearby[i]
        if (other === unit || !other.alive || other.moveTarget == null) continue
        val otherLanding = other.landingMember ?: continue
        if (otherLanding.group !== group || otherLanding.parked) continue
        val otherGeo = host.navigationGuidance.sampleGeodesicDistance(host, other, terrain, other.position, goal)
        if (otherGeo > ownGeoDist + hardR * 0.5) return true
    }
    return false
}

internal fun TerminalLanding.canSettleAtPose(
    host: UnitMovementHost,
    unit: MutableUnit,
    mapW: Double,
    mapH: Double,
    boundR: Double,
    terrainShape: MovementCollisionShape?,
    hullGrid: HullTerrainGrid,
    spatialLayer: SpatialLayer,
): Boolean {
    if (!MapBounds.contains(mapW, mapH, unit.position, if (terrainShape is MovementCollisionShape.Circle) boundR else 0.0)) {
        return false
    }
    if (terrainShape != null && !UnitContact.poseFits(terrainShape, unit.position, unit.heading, hullGrid)) {
        return false
    }
    if (host.landingOccupancy.overlapsAnyActiveClaim(unit, unit.position, unit.heading, host.units, host::knowsRouteOccupant)) {
        return false
    }
    val ownShape = unit.definition.movementCollision
    val ownR = ownShape.boundingRadius
    val queryR = ownR + 30.0
    val near = host.spatialIndex.queryBounds(
        spatialLayer,
        unit.position.x - queryR, unit.position.x + queryR,
        unit.position.y - queryR, unit.position.y + queryR,
        useBufferRadius = false,
    )
    for (i in 0 until near.size) {
        val other = near[i]
        if (other === unit || !other.alive) continue
        if (!UnitContact.shareLayer(unit, other)) continue
        if (other.moveTarget == null) {
            val forceStrict = host.spatialIndex.forceStrictHardHull
            val ownCore = unit.definition.pairHardCoreShape(other.definition, forceStrict)
            val otherCore = other.definition.pairHardCoreShape(unit.definition, forceStrict)
            val clearance = UnitContact.poseClearance(
                ownCore, unit.position, unit.heading,
                otherCore, other.position, other.heading,
            )
            val tangencyEps = max(1e-6, 16.0 * Math.ulp(maxOf(abs(unit.position.x), abs(unit.position.y), ownCore.boundingRadius, otherCore.boundingRadius)))
            if (clearance < -tangencyEps) return false
        }
    }
    return true
}

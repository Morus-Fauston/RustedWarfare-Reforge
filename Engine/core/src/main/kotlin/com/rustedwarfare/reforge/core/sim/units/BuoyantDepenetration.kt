package com.rustedwarfare.reforge.core.sim.units
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.CapsuleGeometry
import com.rustedwarfare.reforge.core.navigation.ContactLayer
import com.rustedwarfare.reforge.core.navigation.DynamicBuildingGrid
import com.rustedwarfare.reforge.core.navigation.HullTerrainGrid
import com.rustedwarfare.reforge.core.navigation.SpatialLayer
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.WorldSpatialIndex
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Unified buoyant surfacing depenetration (ADR-018 / SPEC §4.4.1 / ENG-P020-004):
 *
 * Shared by native/parameterized submarines ([SubmarineMotion]), custom vertical-pose units
 * ([NautilusMotion]), and submerged-to-surface form conversions ([CustomUnitActions]):
 * 1. If the surfacing unit overlaps an immovable surface building or terrain obstacle at its current
 *    horizontal coordinates, slides the surfacing unit itself to the nearest legal **water** pose
 *    outside the building footprint + hull clearance margin.
 * 2. Radially pushes any overlapping movable surface-layer units outward along their capsule/circle
 *    contact normal (falling back to a deterministic heading fan when concentric), propagating
 *    outward across adjacent surface vessels so dense surface blockades part cleanly without
 *    permanent dive-lock or ghost overlap.
 * 3. If an upper surface vessel is completely boxed in by impassable shore/buildings, slides the
 *    surfacing unit to the nearest clear water pose; if a sealed pocket has zero legal solution,
 *    atomically rolls back all candidate shifts and returns `false` so zero hard overlap ever occurs.
 */
internal object BuoyantDepenetration {
    private const val SEPARATION_MARGIN = 0.5
    private const val RADIAL_STEP = 4.0
    private const val ANGULAR_SAMPLES = 32
    private const val MAX_CHAIN_PASSES = 16
    private val DEFLECTION_ANGLES = doubleArrayOf(
        0.0, 15.0, -15.0, 30.0, -30.0, 45.0, -45.0, 60.0, -60.0,
        75.0, -75.0, 90.0, -90.0, 105.0, -105.0, 120.0, -120.0,
        135.0, -135.0, 150.0, -150.0, 165.0, -165.0, 180.0,
    )

    fun canSurfaceAndDepenetrate(
        unit: MutableUnit,
        requestedHeight: Double,
        units: Map<String, MutableUnit>,
        spatialIndex: WorldSpatialIndex,
        map: MapDefinition,
        buildings: DynamicBuildingGrid?,
    ): Boolean {
        val currentLayer = UnitContact.layer(unit)
        val targetLayer = UnitContact.layer(unit, requestedHeight)
        if (currentLayer != ContactLayer.SUBMERGED || targetLayer != ContactLayer.SURFACE) {
            return UnitContact.canChangeHeight(unit, requestedHeight, spatialIndex, map, buildings)
        }
        return depenetrateOnSurface(unit, units, spatialIndex, map, buildings)
    }

    fun depenetrateOnSurface(
        unit: MutableUnit,
        units: Map<String, MutableUnit>,
        spatialIndex: WorldSpatialIndex,
        map: MapDefinition,
        buildings: DynamicBuildingGrid?,
    ): Boolean {
        if (!unit.alive) return false
        val savedPositions = LinkedHashMap<MutableUnit, Position>()
        savedPositions[unit] = unit.position

        // Surfacing from SUBMERGED -> SURFACE always requires emerging onto legal water (never onto dry shore,
        // even when converting into an amphibious HOVER surface form such as nautilusSubmarineSurface).
        val selfWaterGrid = HullTerrainGrid.authoritative(buildings?.collisionMap ?: map, MovementType.WATER)
        val selfShape = unit.definition.movementCollision
        if (!fitsUnitAt(unit, unit.position, selfShape, selfWaterGrid, units, map, requireWater = true)) {
            val escaped = findNearestLegalSelfPose(
                unit = unit,
                shape = selfShape,
                grid = selfWaterGrid,
                units = units,
                map = map,
                requireWater = true,
                avoidSurfaceIndex = null,
            ) ?: return false
            translateUnit(unit, escaped, units, spatialIndex, savedPositions)
        }

        pushOverlappingSurfaceUnits(unit, units, spatialIndex, map, buildings, savedPositions)

        if (hasResidualSurfaceOverlap(unit, selfShape, spatialIndex)) {
            val clearSelf = findNearestLegalSelfPose(
                unit = unit,
                shape = selfShape,
                grid = selfWaterGrid,
                units = units,
                map = map,
                requireWater = true,
                avoidSurfaceIndex = spatialIndex,
            )
            if (clearSelf != null) {
                translateUnit(unit, clearSelf, units, spatialIndex, savedPositions)
            }
        }

        if (hasResidualSurfaceOverlap(unit, selfShape, spatialIndex)) {
            for ((movedUnit, origPos) in savedPositions) {
                translateUnit(movedUnit, origPos, units, spatialIndex, null)
            }
            return false
        }
        return true
    }

    private fun hasResidualSurfaceOverlap(
        anchor: MutableUnit,
        anchorShape: MovementCollisionShape,
        spatialIndex: WorldSpatialIndex,
    ): Boolean {
        val queryR = anchorShape.boundingRadius + 96.0
        val candidates = spatialIndex.queryBounds(
            SpatialLayer.SURFACE,
            anchor.position.x - queryR,
            anchor.position.x + queryR,
            anchor.position.y - queryR,
            anchor.position.y + queryR,
        )
        for (other in candidates) {
            if (other === anchor || !other.alive || other.carriedBy != null || other.attachment != null) continue
            if (UnitContact.layer(other) != ContactLayer.SURFACE) continue
            if (UnitContact.posesOverlap(anchorShape, anchor.position, anchor.heading, other.definition.movementCollision, other.position, other.heading)) {
                return true
            }
        }
        return false
    }

    private fun fitsUnitAt(
        unit: MutableUnit,
        candidate: Position,
        shape: MovementCollisionShape,
        grid: HullTerrainGrid,
        units: Map<String, MutableUnit>,
        map: MapDefinition,
        requireWater: Boolean = false,
        avoidSurfaceIndex: WorldSpatialIndex? = null,
    ): Boolean {
        if (!UnitContact.poseFits(shape, candidate, unit.heading, grid)) return false
        if (requireWater || unit.definition.movement.type == MovementType.WATER || unit.definition.effectiveSubmersible?.diveRequiresOverWater == true) {
            val col = MapBounds.cell(candidate.x, map.tileWidth, map.widthTiles)
            val row = MapBounds.cell(candidate.y, map.tileHeight, map.heightTiles)
            if (!map.isLiquid(col, row) && map.waterBlocking.isBlocked(col, row)) return false
        }
        if (avoidSurfaceIndex != null) {
            val queryR = shape.boundingRadius + 96.0
            val nearSurface = avoidSurfaceIndex.queryBounds(
                SpatialLayer.SURFACE,
                candidate.x - queryR,
                candidate.x + queryR,
                candidate.y - queryR,
                candidate.y + queryR,
            )
            for (other in nearSurface) {
                if (other === unit || !other.alive || other.carriedBy != null || other.attachment != null) continue
                if (UnitContact.layer(other) != ContactLayer.SURFACE) continue
                if (UnitContact.poseClearance(shape, candidate, unit.heading, other.definition.movementCollision, other.position, other.heading) < SEPARATION_MARGIN) {
                    return false
                }
            }
        }
        if (unit.attachmentIds.isNotEmpty()) {
            val saved = unit.position
            val dx = candidate.x - saved.x
            val dy = candidate.y - saved.y
            val childSaved = ArrayList<Pair<MutableUnit, Position>>(unit.attachmentIds.size)
            for (cid in unit.attachmentIds.values) {
                val child = units[cid] ?: continue
                childSaved += child to child.position
                child.position = Position(child.position.x + dx, child.position.y + dy)
            }
            unit.position = candidate
            val ok = try {
                childSaved.all { (child, _) -> UnitAttachments.containsChild(units, child, map) }
            } finally {
                unit.position = saved
                for ((child, pos) in childSaved) child.position = pos
            }
            if (!ok) return false
        }
        return true
    }

    private fun findNearestLegalSelfPose(
        unit: MutableUnit,
        shape: MovementCollisionShape,
        grid: HullTerrainGrid,
        units: Map<String, MutableUnit>,
        map: MapDefinition,
        requireWater: Boolean,
        avoidSurfaceIndex: WorldSpatialIndex?,
    ): Position? {
        val origin = unit.position
        val maxRadius = max(260.0, hypot(map.widthTiles.toDouble() * map.tileWidth, map.heightTiles.toDouble() * map.tileHeight) * 0.5)
        val baseRad = Math.toRadians(unit.heading)
        var r = RADIAL_STEP
        while (r <= maxRadius) {
            var bestAtRing: Position? = null
            var bestDistSq = Double.POSITIVE_INFINITY
            for (i in 0 until ANGULAR_SAMPLES) {
                val angle = baseRad + (2.0 * Math.PI * i) / ANGULAR_SAMPLES
                val rawCand = Position(origin.x + sin(angle) * r, origin.y - cos(angle) * r)
                if (!fitsUnitAt(unit, rawCand, shape, grid, units, map, requireWater, avoidSurfaceIndex)) continue
                var lo = max(0.0, r - RADIAL_STEP)
                var hi = r
                repeat(6) {
                    val mid = 0.5 * (lo + hi)
                    val probe = Position(origin.x + sin(angle) * mid, origin.y - cos(angle) * mid)
                    if (fitsUnitAt(unit, probe, shape, grid, units, map, requireWater, avoidSurfaceIndex)) hi = mid else lo = mid
                }
                val refined = Position(origin.x + sin(angle) * hi, origin.y - cos(angle) * hi)
                val dSq = ScreenPlane.distanceSquared(origin, refined)
                if (dSq < bestDistSq) {
                    bestDistSq = dSq
                    bestAtRing = refined
                }
            }
            if (bestAtRing != null) return bestAtRing
            r += RADIAL_STEP
        }
        return null
    }

    private fun pushOverlappingSurfaceUnits(
        anchor: MutableUnit,
        units: Map<String, MutableUnit>,
        spatialIndex: WorldSpatialIndex,
        map: MapDefinition,
        buildings: DynamicBuildingGrid?,
        savedPositions: MutableMap<MutableUnit, Position>,
    ) {
        val anchorShape = anchor.definition.movementCollision
        val gridCache = HashMap<MovementType, HullTerrainGrid>(4)
        fun gridFor(u: MutableUnit): HullTerrainGrid {
            val mt = when {
                u.amphibiousState != null -> MovementType.WATER
                u.definition.movement.type == MovementType.AIR -> MovementType.WATER
                else -> u.definition.movement.type
            }
            return gridCache.getOrPut(mt) { HullTerrainGrid.authoritative(buildings?.collisionMap ?: map, mt) }
        }

        var searchExtent = anchorShape.boundingRadius + 96.0
        for (pass in 0 until MAX_CHAIN_PASSES) {
            var anyMoved = false
            val rawCandidates = spatialIndex.queryBounds(
                SpatialLayer.SURFACE,
                anchor.position.x - searchExtent,
                anchor.position.x + searchExtent,
                anchor.position.y - searchExtent,
                anchor.position.y + searchExtent,
            )
            val movable = ArrayList<MutableUnit>(rawCandidates.size)
            for (other in rawCandidates) {
                if (other === anchor || !other.alive || other.carriedBy != null || other.attachment != null) continue
                if (other.definition.building != null) continue
                val otherLayer = UnitContact.layer(other)
                if (otherLayer != ContactLayer.SURFACE) continue
                movable.add(other)
            }
            if (movable.isEmpty()) break
            movable.sortWith(
                compareBy<MutableUnit> { ScreenPlane.distanceSquared(anchor.position, it.position) }
                    .thenBy { it.unitId },
            )

            // 1. Push units overlapping the surfacing anchor outward first.
            var coincidentIndex = 0
            for (other in movable) {
                val otherShape = other.definition.movementCollision
                if (!UnitContact.posesOverlap(anchorShape, anchor.position, anchor.heading, otherShape, other.position, other.heading)) {
                    continue
                }
                val dirAngle = outwardDirectionDegrees(
                    fromShape = anchorShape,
                    fromPos = anchor.position,
                    fromHeading = anchor.heading,
                    toShape = otherShape,
                    toPos = other.position,
                    toHeading = other.heading,
                    fallbackAngle = ScreenPlane.normalize(anchor.heading + (coincidentIndex++) * 120.0),
                )
                val otherGrid = gridFor(other)
                val resolved = findSeparatedPose(
                    mover = other,
                    moverShape = otherShape,
                    moverGrid = otherGrid,
                    blockerShape = anchorShape,
                    blockerPos = anchor.position,
                    blockerHeading = anchor.heading,
                    anchor = null,
                    preferredHeadingDeg = dirAngle,
                    units = units,
                    map = map,
                )
                if (resolved != null) {
                    val stepDist = hypot(resolved.x - other.position.x, resolved.y - other.position.y)
                    translateUnit(other, resolved, units, spatialIndex, savedPositions)
                    searchExtent = max(searchExtent, sqrt(ScreenPlane.distanceSquared(anchor.position, resolved)) + otherShape.boundingRadius + 96.0)
                    if (stepDist > 1e-4) anyMoved = true
                }
            }

            // 2. Propagate outward chain depenetration across adjacent movable surface vessels.
            movable.sortWith(
                compareBy<MutableUnit> { ScreenPlane.distanceSquared(anchor.position, it.position) }
                    .thenBy { it.unitId },
            )
            for (i in 0 until movable.size) {
                val inner = movable[i]
                val innerShape = inner.definition.movementCollision
                for (j in i + 1 until movable.size) {
                    val outer = movable[j]
                    val outerShape = outer.definition.movementCollision
                    if (!UnitContact.posesOverlap(innerShape, inner.position, inner.heading, outerShape, outer.position, outer.heading)) {
                        continue
                    }
                    val radialFromAnchor = if (ScreenPlane.distanceSquared(anchor.position, outer.position) > 1e-6) {
                        ScreenPlane.desired(anchor.position, outer.position)
                    } else {
                        ScreenPlane.normalize(anchor.heading + j * 97.5)
                    }
                    val dirAngle = outwardDirectionDegrees(
                        fromShape = innerShape,
                        fromPos = inner.position,
                        fromHeading = inner.heading,
                        toShape = outerShape,
                        toPos = outer.position,
                        toHeading = outer.heading,
                        fallbackAngle = radialFromAnchor,
                    )
                    val outerGrid = gridFor(outer)
                    val resolvedOuter = findSeparatedPose(
                        mover = outer,
                        moverShape = outerShape,
                        moverGrid = outerGrid,
                        blockerShape = innerShape,
                        blockerPos = inner.position,
                        blockerHeading = inner.heading,
                        anchor = anchor,
                        preferredHeadingDeg = dirAngle,
                        units = units,
                        map = map,
                    )
                    if (resolvedOuter != null) {
                        val stepDist = hypot(resolvedOuter.x - outer.position.x, resolvedOuter.y - outer.position.y)
                        translateUnit(outer, resolvedOuter, units, spatialIndex, savedPositions)
                        searchExtent = max(searchExtent, sqrt(ScreenPlane.distanceSquared(anchor.position, resolvedOuter)) + outerShape.boundingRadius + 96.0)
                        if (stepDist > 1e-4) anyMoved = true
                    } else {
                        val innerGrid = gridFor(inner)
                        val reverseAngle = ScreenPlane.normalize(dirAngle + 180.0)
                        val resolvedInner = findSeparatedPose(
                            mover = inner,
                            moverShape = innerShape,
                            moverGrid = innerGrid,
                            blockerShape = outerShape,
                            blockerPos = outer.position,
                            blockerHeading = outer.heading,
                            anchor = anchor,
                            preferredHeadingDeg = reverseAngle,
                            units = units,
                            map = map,
                        )
                        if (resolvedInner != null) {
                            val stepDist = hypot(resolvedInner.x - inner.position.x, resolvedInner.y - inner.position.y)
                            translateUnit(inner, resolvedInner, units, spatialIndex, savedPositions)
                            if (stepDist > 1e-4) anyMoved = true
                        }
                    }
                }
            }

            if (!anyMoved) break
        }
    }

    private fun outwardDirectionDegrees(
        fromShape: MovementCollisionShape,
        fromPos: Position,
        fromHeading: Double,
        toShape: MovementCollisionShape,
        toPos: Position,
        toHeading: Double,
        fallbackAngle: Double,
    ): Double {
        val (a0, a1) = spineEndpoints(fromShape, fromPos, fromHeading)
        val (b0, b1) = spineEndpoints(toShape, toPos, toHeading)
        val sep = closestVectorBetweenSegments(a0, a1, b0, b1)
        if (sep.x * sep.x + sep.y * sep.y > 1e-8) {
            return ScreenPlane.normalize(Math.toDegrees(atan2(sep.x, -sep.y)))
        }
        val cx = toPos.x - fromPos.x
        val cy = toPos.y - fromPos.y
        if (cx * cx + cy * cy > 1e-8) {
            return ScreenPlane.normalize(Math.toDegrees(atan2(cx, -cy)))
        }
        return fallbackAngle
    }

    private fun closestVectorBetweenSegments(p1: Position, q1: Position, p2: Position, q2: Position): Position {
        val d1x = q1.x - p1.x
        val d1y = q1.y - p1.y
        val d2x = q2.x - p2.x
        val d2y = q2.y - p2.y
        val rx = p1.x - p2.x
        val ry = p1.y - p2.y
        val a = d1x * d1x + d1y * d1y
        val e = d2x * d2x + d2y * d2y
        val f = d2x * rx + d2y * ry
        val s: Double
        val t: Double
        if (a <= 1e-12 && e <= 1e-12) {
            s = 0.0; t = 0.0
        } else if (a <= 1e-12) {
            s = 0.0; t = (f / e).coerceIn(0.0, 1.0)
        } else {
            val c = d1x * rx + d1y * ry
            if (e <= 1e-12) {
                t = 0.0; s = (-c / a).coerceIn(0.0, 1.0)
            } else {
                val b = d1x * d2x + d1y * d2y
                val denom = a * e - b * b
                var sCand = if (denom > 1e-12) ((b * f - c * e) / denom).coerceIn(0.0, 1.0) else 0.0
                var tCand = (b * sCand + f) / e
                if (tCand < 0.0) {
                    tCand = 0.0
                    sCand = (-c / a).coerceIn(0.0, 1.0)
                } else if (tCand > 1.0) {
                    tCand = 1.0
                    sCand = ((b - c) / a).coerceIn(0.0, 1.0)
                }
                s = sCand; t = tCand
            }
        }
        val ax = p1.x + d1x * s
        val ay = p1.y + d1y * s
        val bx = p2.x + d2x * t
        val by = p2.y + d2y * t
        return Position(bx - ax, by - ay)
    }

    private fun spineEndpoints(shape: MovementCollisionShape, center: Position, heading: Double): Pair<Position, Position> {
        if (shape is MovementCollisionShape.Rectangle && shape.halfSegment > 0.0) {
            val ax = CapsuleGeometry.spineAxisX(shape, heading) * shape.halfSegment
            val ay = CapsuleGeometry.spineAxisY(shape, heading) * shape.halfSegment
            return Position(center.x - ax, center.y - ay) to Position(center.x + ax, center.y + ay)
        }
        return center to center
    }

    private fun findSeparatedPose(
        mover: MutableUnit,
        moverShape: MovementCollisionShape,
        moverGrid: HullTerrainGrid,
        blockerShape: MovementCollisionShape,
        blockerPos: Position,
        blockerHeading: Double,
        anchor: MutableUnit?,
        preferredHeadingDeg: Double,
        units: Map<String, MutableUnit>,
        map: MapDefinition,
    ): Position? {
        val start = mover.position
        val maxSpan = blockerShape.boundingRadius + moverShape.boundingRadius +
            hypot(start.x - blockerPos.x, start.y - blockerPos.y) + 8.0

        fun clearOfBlockerAndAnchor(cand: Position): Boolean {
            if (UnitContact.poseClearance(moverShape, cand, mover.heading, blockerShape, blockerPos, blockerHeading) < SEPARATION_MARGIN) {
                return false
            }
            if (anchor != null && anchor !== mover) {
                val anchorShape = anchor.definition.movementCollision
                if (UnitContact.poseClearance(moverShape, cand, mover.heading, anchorShape, anchor.position, anchor.heading) < SEPARATION_MARGIN) {
                    return false
                }
            }
            return true
        }

        for (deflect in DEFLECTION_ANGLES) {
            val angleDeg = ScreenPlane.normalize(preferredHeadingDeg + deflect)
            val rad = Math.toRadians(angleDeg)
            val ux = sin(rad)
            val uy = -cos(rad)
            val farProbe = Position(start.x + ux * maxSpan, start.y + uy * maxSpan)
            if (!clearOfBlockerAndAnchor(farProbe)) continue
            var lo = 0.0
            var hi = maxSpan
            repeat(18) {
                val mid = 0.5 * (lo + hi)
                val probe = Position(start.x + ux * mid, start.y + uy * mid)
                if (clearOfBlockerAndAnchor(probe)) hi = mid else lo = mid
            }
            var extra = 0.0
            while (extra <= 64.0) {
                val dist = hi + extra
                val cand = Position(start.x + ux * dist, start.y + uy * dist)
                if (clearOfBlockerAndAnchor(cand) && fitsUnitAt(mover, cand, moverShape, moverGrid, units, map)) {
                    return cand
                }
                extra += if (extra < 16.0) 4.0 else 12.0
            }
        }
        return null
    }

    private fun translateUnit(
        unit: MutableUnit,
        target: Position,
        units: Map<String, MutableUnit>,
        spatialIndex: WorldSpatialIndex,
        savedPositions: MutableMap<MutableUnit, Position>?,
    ) {
        val dx = target.x - unit.position.x
        val dy = target.y - unit.position.y
        if (dx == 0.0 && dy == 0.0) return
        if (savedPositions != null && unit !in savedPositions) {
            savedPositions[unit] = unit.position
        }
        unit.position = target
        unit.mechState?.let { ms ->
            unit.mechState = ms.copy(
                feet = immutable(ms.feet.map { foot ->
                    foot.copy(position = Position(foot.position.x + dx, foot.position.y + dy))
                }),
                gaitPosition = ms.gaitPosition?.let { gp -> Position(gp.x + dx, gp.y + dy) },
            )
        }
        if (unit.attachmentIds.isNotEmpty()) {
            for (cid in unit.attachmentIds.values) {
                val child = units[cid] ?: continue
                child.position = Position(child.position.x + dx, child.position.y + dy)
                spatialIndex.relocate(child)
            }
        }
        spatialIndex.relocate(unit)
    }
}

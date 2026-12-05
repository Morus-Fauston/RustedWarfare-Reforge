package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.*
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

internal data class FactoryBirth(val position: Position, val heading: Double, val target: Position,
    val protection: Float, val fallback: Boolean = false)

/** Capability-driven factory exit geometry and admissibility (zero unit ID whitelists). */
internal object FactoryExit {
    private val CENTRIFUGAL_FAN_ANGLES = doubleArrayOf(0.0, -0.26, 0.26, -0.50, 0.50, -0.72, 0.72)
    private val CENTRIFUGAL_PROBE_ANGLES = doubleArrayOf(0.0, 0.55, -0.55, 1.10, -1.10, 1.65, -1.65, 2.25, -2.25, Math.PI)
    private val CENTRIFUGAL_BLOCKER_ANGLES = doubleArrayOf(0.0, 0.65, -0.65, 1.25, -1.25)
    private val CENTRIFUGAL_STEP_SCALES = doubleArrayOf(1.0, 0.55)

    private fun canSweepTo(
        shape: MovementCollisionShape,
        start: Position,
        end: Position,
        heading: Double,
        grid: HullTerrainGrid,
    ): Boolean {
        if (!UnitContact.poseFits(shape, end, heading, grid)) return false
        return when (shape) {
            is MovementCollisionShape.Circle -> {
                if (shape.radius > 0.0) {
                    CircularTerrain(shape.radius).canReach(grid, start, end)
                } else {
                    val endCol = MapBounds.cell(end.x, grid.tileWidth, grid.columns)
                    val endRow = MapBounds.cell(end.y, grid.tileHeight, grid.rows)
                    if (grid.isCellBlocked(endCol, endRow)) return false
                    !grid.anyBlockedPrim(
                        minOf(start.x, end.x), maxOf(start.x, end.x),
                        minOf(start.y, end.y), maxOf(start.y, end.y),
                    ) { col, row ->
                        PlanningSegmentClearance.entersCellExact(
                            start, end, col, row, grid.tileWidth, grid.tileHeight,
                            col == grid.columns - 1, row == grid.rows - 1,
                        )
                    }
                }
            }
            is MovementCollisionShape.Rectangle -> RectangularTerrain(shape, heading).canReach(grid, start, end)
        }
    }
    fun isNativeSeaDeparture(unit: MutableUnit): Boolean =
        unit.productionOrigin?.let { origin ->
            origin.exitProfile == FactoryExitProfile.NATIVE_SEA ||
                (origin.exitProfile == null && unit.definition.movement.type == MovementType.WATER)
        } == true && unit.originMoveId == "production-exit:${unit.unitId}"

    /** True while any factory-produced unit is executing its initial production exit move. */
    fun isFactoryDeparture(unit: MutableUnit): Boolean =
        unit.productionOrigin != null && unit.originMoveId == "production-exit:${unit.unitId}"

    fun waitingNativeSeaDepartures(map: MapDefinition, units: Map<String, MutableUnit>): Set<String> {
        val waiting = hashSetOf<String>()
        val byFactory = units.values.filter {
            it.alive && it.carriedBy == null && it.moveTarget != null && isNativeSeaDeparture(it)
        }.groupBy { checkNotNull(it.productionOrigin).producerId }
        val priority = compareByDescending<MutableUnit> { it.position.y }.thenBy { it.updateKey }
        for ((producerId, departures) in byFactory) {
            if (departures.size < 2) continue
            val producer = units[producerId] ?: continue
            val building = producer.definition.building ?: continue
            val cells = BuildingTerrain.footprint(map, producer.position, building.footprint, building.anchor)
            val left = cells.minOf { it.first }.toDouble() * map.tileWidth
            val right = (cells.maxOf { it.first } + 1.0) * map.tileWidth
            val south = (cells.maxOf { it.second } + 1.0) * map.tileHeight
            val usingOutlet = departures.filter { unit ->
                val radius = UnitContact.boundingRadius(unit.definition.movementCollision)
                unit.position.y - radius < south && unit.position.x + radius > left && unit.position.x - radius < right
            }
            val leaders = mutableListOf<MutableUnit>()
            for (unit in usingOutlet.sortedWith(priority)) {
                if (leaders.any { UnitContact.shareLayer(unit, it) }) waiting += unit.unitId
                else leaders += unit
            }
        }
        return waiting
    }

    fun supportsSeaFactory(definition: UnitDefinition): Boolean =
        NativeFactoryRules.supportsSeaFactory(definition)

    fun supportsAirFactory(definition: UnitDefinition): Boolean =
        NativeFactoryRules.supportsAirFactory(definition)

    fun supportsMechFactory(definition: UnitDefinition): Boolean =
        NativeFactoryRules.supportsMechFactory(definition)

    fun mobileBirth(factory: MutableUnit, product: UnitDefinition, map: MapDefinition): FactoryBirth? {
        val width = map.widthTiles.toDouble() * map.tileWidth
        val height = map.heightTiles.toDouble() * map.tileHeight
        val radius = product.radius
        if (2 * radius > width || 2 * radius > height) return null
        val home = factory.position
        val blocking = map.blockingFor(product.movement.type)
        val center = Position(home.x.coerceIn(radius, width - radius), home.y.coerceIn(radius, height - radius))
        val headings = listOf(180.0, 90.0, -90.0, 0.0).map { ScreenPlane.normalize(factory.heading + it) }
        fun along(heading: Double, distance: Double): Position {
            val angle = Math.toRadians(heading)
            return Position(center.x + sin(angle) * distance, center.y - cos(angle) * distance)
        }
        fun eligible(point: Position): Boolean {
            if (!MapBounds.contains(width, height, point, radius)) return false
            if (product.movement.type == MovementType.AIR) return true
            val left = MapBounds.cell(point.x - radius, map.tileWidth, map.widthTiles)
            val right = MapBounds.cell(point.x + radius, map.tileWidth, map.widthTiles)
            val top = MapBounds.cell(point.y - radius, map.tileHeight, map.heightTiles)
            val bottom = MapBounds.cell(point.y + radius, map.tileHeight, map.heightTiles)
            return (left..right).all { x -> (top..bottom).none { y -> blocking.isBlocked(x, y) } }
        }
        val distance = factory.definition.radius + radius + 2.0
        val heading = headings.firstOrNull { eligible(along(it, distance)) }
            ?: return center.takeIf(::eligible)?.let { FactoryBirth(it, factory.heading, it, 30f, true) }
        val birth = along(heading, distance)
        val exit = along(heading, distance + 30.0).takeIf(::eligible) ?: birth
        return FactoryBirth(birth, heading, exit, 30f)
    }

    fun departingSeaFactoryCells(map: MapDefinition, unit: MutableUnit, producer: MutableUnit?,
                                 next: Position, shape: MovementCollisionShape,
                                 requireExitOrder: Boolean = true): Set<Pair<Int, Int>> =
        BuildingOverlapEscape.departingSeaFactoryCells(map, unit, producer, next, shape, requireExitOrder)

    fun departingOverlappedBuildingCells(
        map: MapDefinition,
        buildingTerrain: BuildingTerrain,
        spatialIndex: WorldSpatialIndex?,
        units: Map<String, MutableUnit>,
        unit: MutableUnit,
        next: Position,
        shape: MovementCollisionShape,
    ): Set<Pair<Int, Int>> =
        BuildingOverlapEscape.departingOverlappedBuildingCells(
            map = map,
            buildingTerrain = buildingTerrain,
            spatialIndex = spatialIndex,
            units = units,
            unit = unit,
            next = next,
            shape = shape,
        )

    fun birth(factory: MutableUnit, product: UnitDefinition, map: MapDefinition): FactoryBirth {
        if (factory.definition.production?.exitProfile == FactoryExitProfile.AUTHORED_MOBILE)
            return checkNotNull(mobileBirth(factory, product, map)) { "Mobile factory completed without a valid exit" }
        if (factory.definition.production?.exitProfile == FactoryExitProfile.NATIVE_EXPERIMENTAL) {
            val speed = product.movement.moveSpeed.toFloat()
            val protection = 70f + (if (speed < .75f) 30f else 0f) + (if (speed < .55f) 20f else 0f)
            return FactoryBirth(Position(factory.position.x, maxOf(factory.position.y + 5.0,
                factory.position.y - 100.0 + product.radius)), 180.0,
                Position(factory.position.x - 1.0, factory.position.y + factory.definition.radius * 3.0), protection)
        }
        if (factory.definition.production?.exitProfile == FactoryExitProfile.CUSTOM_NAUTILUS) {
            // Original custom F first writes world-axis offsets, then the general exit helper.
            val angle = factory.heading.toFloat() - 90f
            val side = if (factory.productionSide) -7f else 7f
            val x = factory.position.x.toFloat() + GroundMath.cos(angle) * 30f + GroundMath.cos(angle + 90f) * side
            val y = factory.position.y.toFloat() + GroundMath.sin(angle) * 30f + GroundMath.sin(angle + 90f) * side
            val candidates = listOf(x to y, x + 10f to y, x - 10f to y, x - 20f to y + 10f, x - 20f to y - 10f)
            val blocking = map.blockingFor(product.movement.type)
            val chosen = candidates.firstOrNull { (px, py) ->
                val column = (px / map.tileWidth).toInt(); val row = (py / map.tileHeight).toInt()
                column in 0 until map.widthTiles && row in 0 until map.heightTiles && !blocking.isBlocked(column, row)
            } ?: return FactoryBirth(Position(factory.position.x, factory.position.y + 30.0), 180.0,
                Position(factory.position.x - 1.0, factory.position.y + 90.0), 30f, true)
            val point = Position(chosen.first.toDouble(), chosen.second.toDouble())
            val away = angle + side
            return FactoryBirth(point, factory.heading,
                Position((chosen.first + GroundMath.cos(away) * 110f).toDouble(),
                    (chosen.second + GroundMath.sin(away) * 110f).toDouble()), 45f)
        }
        if (factory.definition.production?.exitProfile == FactoryExitProfile.NATIVE_SEA) {
            val speed = product.movement.moveSpeed.toFloat()
            val protection = 30f + (if (speed < .75f) 30f else 0f) + (if (speed < .55f) 20f else 0f)
            return FactoryBirth(Position(factory.position.x, maxOf(factory.position.y + 5.0,
                factory.position.y - 20.0 + product.radius)), 180.0,
                Position(factory.position.x - 1.0, factory.position.y + 135.0), protection)
        }
        if (factory.definition.production?.exitProfile != FactoryExitProfile.CUSTOM_MECH)
            return FactoryBirth(Position(factory.position.x, factory.position.y + 5.0), 180.0,
                Position(factory.position.x - 1.0, factory.position.y + 90.0), 30f)
        val side = if (factory.productionSide) -7.0 else 7.0
        val heading = ScreenPlane.normalize(factory.heading + 180.0)
        val forward = Math.toRadians(heading)
        val across = Math.toRadians(factory.heading + 90.0)
        val x = factory.position.x - sin(forward) + sin(across) * side
        val y = factory.position.y + cos(forward) - cos(across) * side
        val candidates = listOf(Position(x, y), Position(x + 10.0, y), Position(x - 10.0, y),
            Position(x - 20.0, y + 10.0), Position(x - 20.0, y - 10.0))
        val chosen = candidates.firstOrNull { point ->
            MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth, map.heightTiles.toDouble() * map.tileHeight,
                point, product.radius) && !map.blocking.isBlocked(
                MapBounds.cell(point.x, map.tileWidth, map.widthTiles), MapBounds.cell(point.y, map.tileHeight, map.heightTiles))
        }
        if (chosen == null) return FactoryBirth(Position(factory.position.x, factory.position.y - 1.0), 180.0,
            Position(factory.position.x - if (factory.productionSide) 0.0 else 1.0, factory.position.y + 120.0), 30f, true)
        val exitAngle = Math.toRadians(heading + side)
        return FactoryBirth(chosen, heading, Position(chosen.x + sin(exitAngle) * 120.0,
            chosen.y - cos(exitAngle) * 120.0), 45f)
    }

    /**
     * Radial centrifugal factory-interior ejection pass (离中心越近，离心推挤力越大).
     *
     * Whenever any non-air mobile unit with `birthRemaining == 0f` is trapped inside a live
     * non-sea stationary factory footprint — either mutually overlapping another unit (concentric
     * birth stack) or stalled/stopped/order-overridden by AI/player — applies a deterministic
     * center-peaked outward ejection displacement (1.8× speed at dead center tapering smoothly to
     * 0.4× at the outer footprint perimeter). Releases ONLY the factory's own footprint cells so
     * cliffs, water, map borders, and external buildings remain strictly solid, while pushing
     * displaceable doorway blockers radially outward so units cannot deadlock at the mouth.
     *
     * Healthy single units smoothly exiting on schedule (`birthRemaining > 0f`, or clear of peers
     * with no stall flags) and lone units explicitly stopped with no peer overlap are never touched,
     * preserving exact nominal exit trajectories and all public scenario contracts.
     */
    fun applyCentrifugalFactoryEjection(
        map: MapDefinition,
        buildingTerrain: BuildingTerrain?,
        spatialIndex: WorldSpatialIndex,
        orderedUnits: Collection<MutableUnit>,
        units: Map<String, MutableUnit>,
        delta: Double,
        canEjectInside: (MutableUnit) -> Boolean,
        canDisplace: (MutableUnit) -> Boolean,
        onRelocated: (MutableUnit) -> Unit,
    ) {
        if (delta <= 0.0 || buildingTerrain == null) return
        val collisionMap = buildingTerrain.collisionMap
        val maxStepCap = minOf(map.tileWidth, map.tileHeight) * 0.45
        var displacedBlockers: HashSet<String>? = null

        for (fac in orderedUnits) {
            if (!fac.alive || fac.reclaimed || fac.carriedBy != null) continue
            val building = fac.definition.building ?: continue
            val production = fac.definition.production ?: continue
            val isNativeSea = production.exitProfile == FactoryExitProfile.NATIVE_SEA

            val facCells = buildingTerrain.footprintCells(map, fac.position, building.footprint, building.anchor)
            if (facCells.isEmpty()) continue
            var minC = Int.MAX_VALUE
            var maxC = Int.MIN_VALUE
            var minR = Int.MAX_VALUE
            var maxR = Int.MIN_VALUE
            for ((c, r) in facCells) {
                if (c < minC) minC = c
                if (c > maxC) maxC = c
                if (r < minR) minR = r
                if (r > maxR) maxR = r
            }
            val west = minC.toDouble() * map.tileWidth
            val east = (maxC + 1.0) * map.tileWidth
            val north = minR.toDouble() * map.tileHeight
            val south = (maxR + 1.0) * map.tileHeight
            val cx = (west + east) * 0.5
            val cy = (north + south) * 0.5
            val halfDiag = hypot((east - west) * 0.5, (south - north) * 0.5)

            var inside: MutableList<MutableUnit>? = null
            val apronMargin = 64.0
            spatialIndex.forEachInBoundsUnordered(
                SpatialLayer.SURFACE,
                west - apronMargin, east + apronMargin,
                north - apronMargin, south + apronMargin,
            ) { candidate ->
                if (candidate !== fac &&
                    candidate.alive &&
                    !candidate.reclaimed &&
                    candidate.carriedBy == null &&
                    candidate.attachment == null &&
                    candidate.definition.building == null &&
                    candidate.birthRemaining == 0f &&
                    candidate.productionOrigin?.producerId == fac.unitId
                ) {
                    val mt = UnitLocomotion.movement(candidate).type
                    if (mt != MovementType.AIR && mt != MovementType.NONE) {
                        val shape = candidate.definition.movementCollision
                        val br = shape.boundingRadius
                        val ux = candidate.position.x
                        val uy = candidate.position.y
                        val overlapsFac = ux + br >= west && ux - br <= east && uy + br >= north && uy - br <= south &&
                            CapsuleGeometry.overlapsAxisAlignedRect(shape, candidate.position, candidate.heading, west, east, north, south)
                        val inApron = overlapsFac || (hypot(ux - cx, uy - cy) <= halfDiag + br + 44.0)
                        if (inApron) {
                            val list = inside ?: ArrayList<MutableUnit>(4).also { inside = it }
                            list.add(candidate)
                        }
                    }
                }
                false
            }
            val trapped = inside ?: continue
            if (trapped.size > 1) trapped.sortBy { it.updateKey }

            for (u in trapped) {
                val movement = UnitLocomotion.movement(u)
                val uLayer = UnitContact.layer(u) ?: continue
                val shape = u.definition.movementCollision
                val br = shape.boundingRadius
                val maxSpeed = UnitLocomotion.effectiveMaximumSpeed(u, movement)
                if (maxSpeed <= 0.0) continue
                val overlapsFac = CapsuleGeometry.overlapsAxisAlignedRect(shape, u.position, u.heading, west, east, north, south)
                // For sea factories, only resolve post-exit apron residual overlap (never disturb nominal sea dock choreography).
                if (isNativeSea && (overlapsFac || !u.centrifugalEjecting)) continue
                // Units actively driving out under one-way factory-exit phasing do not need centrifugal hijacking;
                // only eject phasing units that were stopped or genuinely stalled inside.
                if (u.factoryExitPhasing && overlapsFac && u.moveTarget != null &&
                    u.stalledRouteTicks < 2L && u.terrainCorrectionTime < 2.0
                ) continue
                // Outside the factory footprint, ONLY separate residual overlap for units actively emerging
                // from centrifugal ejection OR genuinely stalled in contact in the doorway apron (never
                // perturb normally-exited units that merely graze a passing peer for 1 tick with zero stall).
                if (!overlapsFac && !u.centrifugalEjecting && u.stalledRouteTicks < 2L && u.hardContactLimitedTicks < 2L) continue
                if (overlapsFac) {
                    if (!canEjectInside(u)) continue
                } else {
                    if (!canDisplace(u)) continue
                }

                // Detect peer overlap around u on the same contact layer (sorted by updateKey for exact determinism;
                // ignore freshly-born peers still inside their birthRemaining > 0f window).
                var overlappingPeers: MutableList<MutableUnit>? = null
                val peerScanR = br + 56.0
                spatialIndex.forEachInBoundsUnordered(
                    SpatialLayer.fromContact(uLayer),
                    u.position.x - peerScanR, u.position.x + peerScanR,
                    u.position.y - peerScanR, u.position.y + peerScanR,
                ) { other ->
                    if (other !== u && other.alive && !other.reclaimed &&
                        other.carriedBy == null && other.attachment == null &&
                        other.definition.building == null && other.birthRemaining == 0f &&
                        (overlapsFac || !other.factoryExitPhasing) &&
                        UnitContact.layer(other) == uLayer &&
                        UnitContact.posesOverlap(shape, u.position, u.heading, other.definition.movementCollision, other.position, other.heading)
                    ) {
                        val list = overlappingPeers ?: ArrayList<MutableUnit>(4).also { overlappingPeers = it }
                        list.add(other)
                    }
                    false
                }
                val overlapsPeer = overlappingPeers != null
                var repX = 0.0
                var repY = 0.0
                val peers = overlappingPeers
                if (peers != null) {
                    if (peers.size > 1) peers.sortBy { it.updateKey }
                    for (other in peers) {
                        val dx = u.position.x - other.position.x
                        val dy = u.position.y - other.position.y
                        val d = hypot(dx, dy)
                        if (d > 1e-6) {
                            repX += dx / d
                            repY += dy / d
                        }
                    }
                }

                // Outside the factory footprint, clear the ejection flag once free of residual peer overlap.
                if (!overlapsFac && !overlapsPeer) {
                    u.centrifugalEjecting = false
                    continue
                }

                val stalledInside = overlapsFac && (
                    u.centrifugalEjecting ||
                        u.terrainCorrectionTime >= 2.0 ||
                        u.stalledRouteTicks >= 2L ||
                        u.hardContactLimitedTicks >= 2L
                    )
                if (!overlapsPeer && !stalledInside) continue
                // Never hijack a unit that is already driving out freely at cruising speed with zero stall flags.
                if (overlapsFac &&
                    !u.centrifugalEjecting &&
                    u.moveTarget != null &&
                    abs(u.speed) > maxSpeed * 0.35 &&
                    u.stalledRouteTicks == 0L &&
                    u.hardContactLimitedTicks == 0L &&
                    u.terrainCorrectionTime == 0.0
                ) continue

                // Center-peaked radial centrifugal force: stronger the closer to factory center
                val rx = u.position.x - cx
                val ry = u.position.y - cy
                val dist = hypot(rx, ry)
                val escapeR = maxOf(1.0, halfDiag + br)
                val normDist = (dist / escapeR).coerceIn(0.0, 1.0)
                val centerProximity = (1.0 - normDist) * (1.0 - normDist)
                val rawPushDist = if (overlapsFac) {
                    maxSpeed * (0.40 + 1.40 * centerProximity) * delta
                } else {
                    maxSpeed * 0.75 * delta
                }
                val pushDist = minOf(rawPushDist, maxStepCap)

                // Primary outward direction: deterministic south-fan in concentric core, radial + peer repulsion outside core
                val baseDirX: Double
                val baseDirY: Double
                val unitSeed = u.unitId.hashCode() and Int.MAX_VALUE
                if (!overlapsFac) {
                    val rLen = hypot(repX, repY)
                    if (rLen > 1e-6) {
                        var ox = repX / rLen
                        var oy = repY / rLen
                        // Never steer an apron unit back toward its producer footprint center when
                        // separating from a doorway blocker positioned outside the exit mouth:
                        // remove the inward component along (rx, ry) while keeping the full tangential separation.
                        if (dist > 1e-6) {
                            val outX = rx / dist
                            val outY = ry / dist
                            val inwardDot = ox * outX + oy * outY
                            if (inwardDot < 0.0) {
                                ox = ox - inwardDot * outX + outX * 0.15
                                oy = oy - inwardDot * outY + outY * 0.15
                                val bLen = hypot(ox, oy)
                                if (bLen > 1e-6) {
                                    ox /= bLen
                                    oy /= bLen
                                } else {
                                    val a = CENTRIFUGAL_FAN_ANGLES[unitSeed % CENTRIFUGAL_FAN_ANGLES.size]
                                    ox = sin(a); oy = cos(a)
                                }
                            }
                        }
                        baseDirX = ox
                        baseDirY = oy
                    } else if (dist > 1e-6) {
                        baseDirX = rx / dist
                        baseDirY = ry / dist
                    } else {
                        val a = CENTRIFUGAL_FAN_ANGLES[unitSeed % CENTRIFUGAL_FAN_ANGLES.size]
                        baseDirX = sin(a); baseDirY = cos(a)
                    }
                } else if (dist < 8.0) {
                    val slotIdx = unitSeed % CENTRIFUGAL_FAN_ANGLES.size
                    val a = CENTRIFUGAL_FAN_ANGLES[slotIdx]
                    baseDirX = sin(a)
                    baseDirY = cos(a)
                } else {
                    var vx = rx / dist
                    var vy = ry / dist + 0.25
                    if (overlapsPeer) {
                        val rLen = hypot(repX, repY)
                        if (rLen > 1e-6) {
                            vx += (repX / rLen) * 0.65
                            vy += (repY / rLen) * 0.65
                        } else {
                            val jitter = if ((unitSeed and 1) == 0) 0.22 else -0.22
                            val c = cos(jitter); val s = sin(jitter)
                            val nx = vx * c - vy * s
                            val ny = vx * s + vy * c
                            vx = nx; vy = ny
                        }
                    }
                    val vLen = hypot(vx, vy).coerceAtLeast(1e-6)
                    baseDirX = vx / vLen
                    baseDirY = vy / vLen
                }

                val ordinaryGrid = HullTerrainGrid.authoritative(collisionMap, movement.type)
                val leavingGrid = if (overlapsFac) {
                    checkNotNull(BuildingOverlapEscape.leavingGrid(collisionMap, map, movement.type, facCells, ordinaryGrid))
                } else ordinaryGrid

                var applied = false
                outer@ for (scale in CENTRIFUGAL_STEP_SCALES) {
                    val stepLen = pushDist * scale
                    if (stepLen <= 1e-6) continue
                    for (rot in CENTRIFUGAL_PROBE_ANGLES) {
                        val cr = cos(rot)
                        val sr = sin(rot)
                        val ax = baseDirX * cr - baseDirY * sr
                        val ay = baseDirX * sr + baseDirY * cr
                        val cand = Position(u.position.x + ax * stepLen, u.position.y + ay * stepLen)
                        val candDist = hypot(cand.x - cx, cand.y - cy)
                        // Strictly keep outward progress outside the core when escaping factory center;
                        // inside the core (dist < 8.0) allow full-360° probes so walled-in units can still escape north.
                        if (overlapsFac && dist >= 8.0 && rot != 0.0 && candDist < dist - 0.5) continue
                        if (!MapBounds.containsHull(map, cand, u.heading, shape)) continue
                        if (!overlapsFac && CapsuleGeometry.overlapsAxisAlignedRect(shape, cand, u.heading, west, east, north, south)) continue
                        if (!canSweepTo(shape, u.position, cand, u.heading, leavingGrid)) continue
                        if (!UnitAttachments.containsAdjustedSlots(units, u, map, cand)) continue

                        // Inspect surface peers at candidate pose
                        val newBlockers = ArrayList<MutableUnit>(2)
                        var blockedByNonDisplaceable = false
                        spatialIndex.forEachInBoundsUnordered(
                            SpatialLayer.fromContact(uLayer),
                            cand.x - peerScanR, cand.x + peerScanR,
                            cand.y - peerScanR, cand.y + peerScanR,
                        ) { other ->
                            val ignoreOtherPhasing = other.factoryExitPhasing && (!overlapsFac || other.moveTarget != null)
                            if (other !== u && other.alive && !other.reclaimed &&
                                other.carriedBy == null && other.attachment == null &&
                                other.definition.building == null && !ignoreOtherPhasing && UnitContact.layer(other) == uLayer &&
                                UnitContact.posesOverlap(shape, cand, u.heading, other.definition.movementCollision, other.position, other.heading)
                            ) {
                                val wasAlreadyOverlapping = UnitContact.posesOverlap(
                                    shape, u.position, u.heading,
                                    other.definition.movementCollision, other.position, other.heading,
                                )
                                if (wasAlreadyOverlapping) {
                                    val otherInsideFac = CapsuleGeometry.overlapsAxisAlignedRect(
                                        other.definition.movementCollision, other.position, other.heading,
                                        west, east, north, south,
                                    )
                                    val prevPeerDist = hypot(u.position.x - other.position.x, u.position.y - other.position.y)
                                    val nextPeerDist = hypot(cand.x - other.position.x, cand.y - other.position.y)
                                    if (!overlapsFac) {
                                        val otherDist = hypot(other.position.x - cx, other.position.y - cy)
                                        if (otherDist >= dist - 1.0 &&
                                            displacedBlockers?.contains(other.unitId) != true &&
                                            canDisplace(other)
                                        ) {
                                            // Outer doorway blocker overlapped upon exiting factory phasing: push it radially outward too.
                                            newBlockers.add(other)
                                        } else if (nextPeerDist <= prevPeerDist + 1e-6) {
                                            // Apron residual pair separation: strictly require pairwise separation increase.
                                            blockedByNonDisplaceable = true
                                            return@forEachInBoundsUnordered true
                                        }
                                    } else if (!otherInsideFac) {
                                        // Peer already cleared factory: push it radially outward too instead of merging into it
                                        if ((displacedBlockers?.contains(other.unitId) == true) || !canDisplace(other)) {
                                            blockedByNonDisplaceable = true
                                            return@forEachInBoundsUnordered true
                                        }
                                        newBlockers.add(other)
                                    } else if (candDist < dist - 1e-6 || nextPeerDist < prevPeerDist - 1e-6) {
                                        // Never push u deeper into an overlapped peer inside the factory
                                        blockedByNonDisplaceable = true
                                        return@forEachInBoundsUnordered true
                                    }
                                } else {
                                    if ((displacedBlockers?.contains(other.unitId) == true) || !canDisplace(other)) {
                                        blockedByNonDisplaceable = true
                                        return@forEachInBoundsUnordered true
                                    }
                                    newBlockers.add(other)
                                }
                            }
                            false
                        }
                        if (blockedByNonDisplaceable) continue

                        if (newBlockers.isEmpty()) {
                            u.position = cand
                            u.centrifugalEjecting = true
                            if (u.factoryExitPhasing) {
                                BuildingOverlapEscape.refreshFactoryExitPhasing(map, buildingTerrain, units, u)
                            }
                            if (u.nav.consecutiveContactRollbacks != 0 || u.nav.startFloorBackoffUntilStep != 0L) {
                                u.nav = u.nav.copy(consecutiveContactRollbacks = 0, startFloorBackoffUntilStep = 0L)
                            }
                            onRelocated(u)
                            applied = true
                            break@outer
                        }

                        // Push displaceable doorway blockers radially outward from factory center in a farthest-first
                        // wave (up to depth 4 / 6 units) so 2-3 deep doorway queues clear cleanly without deadlocking.
                        val wave = ArrayList<MutableUnit>(6)
                        val waveSet = HashSet<String>(8)
                        waveSet.add(u.unitId)
                        if (newBlockers.size > 1) newBlockers.sortBy { it.updateKey }
                        for (b in newBlockers) {
                            if (waveSet.add(b.unitId)) wave.add(b)
                        }
                        var waveCursor = 0
                        var waveBlocked = false
                        while (waveCursor < wave.size && wave.size < 6) {
                            val cur = wave[waveCursor++]
                            val curMove = UnitLocomotion.movement(cur)
                            val curShape = cur.definition.movementCollision
                            val curMaxSpd = UnitLocomotion.effectiveMaximumSpeed(cur, curMove)
                            if (curMaxSpd <= 0.0) {
                                waveBlocked = true
                                break
                            }
                            val curStep = minOf(stepLen * 1.20, curMaxSpd * 1.40 * delta, maxStepCap)
                            val crx = cur.position.x - cx
                            val cry = cur.position.y - cy
                            val cd = hypot(crx, cry)
                            val cDirX = if (cd > 1e-6) crx / cd else ax
                            val cDirY = if (cd > 1e-6) cry / cd else ay
                            val probePos = Position(cur.position.x + cDirX * curStep, cur.position.y + cDirY * curStep)
                            val cScan = curShape.boundingRadius + 56.0
                            val discovered = ArrayList<MutableUnit>(2)
                            spatialIndex.forEachInBoundsUnordered(
                                SpatialLayer.fromContact(uLayer),
                                probePos.x - cScan, probePos.x + cScan,
                                probePos.y - cScan, probePos.y + cScan,
                            ) { nextPeer ->
                                if (nextPeer.unitId !in waveSet && nextPeer.alive && !nextPeer.reclaimed &&
                                    nextPeer.carriedBy == null && nextPeer.attachment == null &&
                                    nextPeer.definition.building == null && !nextPeer.factoryExitPhasing && UnitContact.layer(nextPeer) == uLayer &&
                                    UnitContact.posesOverlap(curShape, probePos, cur.heading, nextPeer.definition.movementCollision, nextPeer.position, nextPeer.heading) &&
                                    !UnitContact.posesOverlap(curShape, cur.position, cur.heading, nextPeer.definition.movementCollision, nextPeer.position, nextPeer.heading)
                                ) {
                                    if ((displacedBlockers?.contains(nextPeer.unitId) == true) || !canDisplace(nextPeer)) {
                                        waveBlocked = true
                                        return@forEachInBoundsUnordered true
                                    }
                                    discovered.add(nextPeer)
                                }
                                false
                            }
                            if (waveBlocked) break
                            if (discovered.size > 1) discovered.sortBy { it.updateKey }
                            for (dPeer in discovered) {
                                if (wave.size < 6 && waveSet.add(dPeer.unitId)) wave.add(dPeer)
                            }
                        }
                        if (waveBlocked) continue

                        // Sort farthest from factory center first so outer peers vacate space for inner peers
                        wave.sortWith(
                            compareByDescending<MutableUnit> { hypot(it.position.x - cx, it.position.y - cy) }
                                .thenBy { it.updateKey },
                        )
                        val plannedPos = HashMap<String, Position>(wave.size + 1)
                        plannedPos[u.unitId] = cand
                        val plannedPushes = ArrayList<Pair<MutableUnit, Position>>(wave.size)
                        var allBlockersClear = true
                        for (b in wave) {
                            val bMove = UnitLocomotion.movement(b)
                            val bShape = b.definition.movementCollision
                            val bMaxSpd = UnitLocomotion.effectiveMaximumSpeed(b, bMove)
                            if (bMaxSpd <= 0.0) {
                                allBlockersClear = false
                                break
                            }
                            val bStep = minOf(stepLen * 1.25, bMaxSpd * 1.45 * delta, maxStepCap)
                            val brx = b.position.x - cx
                            val bry = b.position.y - cy
                            val bd = hypot(brx, bry)
                            val bBaseX = if (bd > 1e-6) brx / bd else ax
                            val bBaseY = if (bd > 1e-6) bry / bd else ay
                            val bOrdGrid = HullTerrainGrid.authoritative(collisionMap, bMove.type)
                            val bOverlapsFac = CapsuleGeometry.overlapsAxisAlignedRect(bShape, b.position, b.heading, west, east, north, south)
                            val bGrid = if (bOverlapsFac) {
                                checkNotNull(BuildingOverlapEscape.leavingGrid(collisionMap, map, bMove.type, facCells, bOrdGrid))
                            } else bOrdGrid

                            var chosenBPos: Position? = null
                            for (bRot in CENTRIFUGAL_BLOCKER_ANGLES) {
                                val bc = cos(bRot); val bs = sin(bRot)
                                val bax = bBaseX * bc - bBaseY * bs
                                val bay = bBaseX * bs + bBaseY * bc
                                val bCand = Position(b.position.x + bax * bStep, b.position.y + bay * bStep)
                                if (!MapBounds.containsHull(map, bCand, b.heading, bShape)) continue
                                if (!canSweepTo(bShape, b.position, bCand, b.heading, bGrid)) continue
                                if (!UnitAttachments.containsAdjustedSlots(units, b, map, bCand)) continue
                                if (UnitContact.posesOverlap(shape, cand, u.heading, bShape, bCand, b.heading)) {
                                    val wasAlreadyOverlappingU = UnitContact.posesOverlap(
                                        shape, u.position, u.heading, bShape, b.position, b.heading,
                                    )
                                    if (!wasAlreadyOverlappingU) continue
                                    val prevDistUB = hypot(b.position.x - u.position.x, b.position.y - u.position.y)
                                    val nextDistUB = hypot(bCand.x - cand.x, bCand.y - cand.y)
                                    if (nextDistUB <= prevDistUB + 1e-6) continue
                                }
                                var hitsOther = false
                                val bScan = bShape.boundingRadius + 56.0
                                spatialIndex.forEachInBoundsUnordered(
                                    SpatialLayer.fromContact(uLayer),
                                    bCand.x - bScan, bCand.x + bScan,
                                    bCand.y - bScan, bCand.y + bScan,
                                ) { third ->
                                    if (third !== u && third !== b && third.alive && !third.reclaimed &&
                                        third.carriedBy == null && third.attachment == null &&
                                        third.definition.building == null && !third.factoryExitPhasing && UnitContact.layer(third) == uLayer
                                    ) {
                                        val thirdPos = plannedPos[third.unitId] ?: third.position
                                        if (UnitContact.posesOverlap(bShape, bCand, b.heading, third.definition.movementCollision, thirdPos, third.heading)) {
                                            val wasAlreadyOverlappingThird = UnitContact.posesOverlap(
                                                bShape, b.position, b.heading,
                                                third.definition.movementCollision, third.position, third.heading,
                                            )
                                            if (!wasAlreadyOverlappingThird) {
                                                hitsOther = true
                                                return@forEachInBoundsUnordered true
                                            }
                                            val prevThirdDist = hypot(b.position.x - third.position.x, b.position.y - third.position.y)
                                            val nextThirdDist = hypot(bCand.x - thirdPos.x, bCand.y - thirdPos.y)
                                            if (nextThirdDist < prevThirdDist - 1e-6) {
                                                hitsOther = true
                                                return@forEachInBoundsUnordered true
                                            }
                                        }
                                    }
                                    false
                                }
                                if (hitsOther) continue
                                if (plannedPushes.any { (prevB, prevPos) ->
                                        UnitContact.posesOverlap(bShape, bCand, b.heading, prevB.definition.movementCollision, prevPos, prevB.heading)
                                    }
                                ) continue
                                chosenBPos = bCand
                                break
                            }
                            if (chosenBPos == null) {
                                allBlockersClear = false
                                break
                            }
                            plannedPos[b.unitId] = chosenBPos
                            plannedPushes.add(b to chosenBPos)
                        }
                        if (allBlockersClear) {
                            val pushed = displacedBlockers ?: HashSet<String>(8).also { displacedBlockers = it }
                            for ((b, bPos) in plannedPushes) {
                                b.position = bPos
                                if (b.productionOrigin?.producerId == fac.unitId) {
                                    b.centrifugalEjecting = true
                                }
                                pushed.add(b.unitId)
                                onRelocated(b)
                            }
                            u.position = cand
                            u.centrifugalEjecting = true
                            if (u.factoryExitPhasing) {
                                BuildingOverlapEscape.refreshFactoryExitPhasing(map, buildingTerrain, units, u)
                            }
                            if (u.nav.consecutiveContactRollbacks != 0 || u.nav.startFloorBackoffUntilStep != 0L) {
                                u.nav = u.nav.copy(consecutiveContactRollbacks = 0, startFloorBackoffUntilStep = 0L)
                            }
                            onRelocated(u)
                            applied = true
                            break@outer
                        }
                    }
                }
                // Note: if completely walled in by cliffs/external buildings on all 360°, leave safely in place.
                if (!applied) continue
            }
        }
    }
}

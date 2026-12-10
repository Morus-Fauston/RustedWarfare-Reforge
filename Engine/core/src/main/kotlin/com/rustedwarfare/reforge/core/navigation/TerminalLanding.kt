package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import com.rustedwarfare.reforge.core.sim.MapBounds
import com.rustedwarfare.reforge.core.sim.MutableUnit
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


internal object TerminalLanding {
    internal data class Decision(
        val flankAim: Position?,
        val settleNow: Boolean,
        val inClusterZone: Boolean,
        val updatedMember: LandingMember,
    )

    internal const val SETTLE_STALL_TICKS = 16L
    internal const val HIGH_SPEED_STALL_TICKS = 32L
    internal const val THROAT_DEADLOCK_SETTLE_TICKS = 48L
    internal const val OVERFLOW_STALL_TICKS = 20L
    internal const val ZERO_SEED_NUCLEATION_TICKS = 8L
    internal const val RADIAL_PROGRESS_EPS = 1.25

    /**
     * Zero-allocation O(1) spatial pre-check used by [UnitMovementOrchestrator] to skip full
     * terminal landing & LOS evaluation while a unit is far en route outside `landingZoneR`.
     */
    fun hasNearbySettledSameGroupPeer(
        host: UnitMovementHost,
        unit: MutableUnit,
        group: GroupMoveRequest,
        hardR: Double,
    ): Boolean {
        val isFactoryFan = group.noParkingCorridor != null
        if (!isFactoryFan && !host.spatialIndex.hasAnyParkedInGroup(group)) return false
        val layer = UnitContact.layer(unit) ?: return false
        val spatialLayer = SpatialLayer.fromContact(layer)
        val edgeQueryR = hardR + max(36.0, hardR * 1.25)
        var found = false
        host.spatialIndex.forEachInBoundsUnordered(
            spatialLayer,
            unit.position.x - edgeQueryR, unit.position.x + edgeQueryR,
            unit.position.y - edgeQueryR, unit.position.y + edgeQueryR,
            useBufferRadius = false,
        ) { other ->
            val isSettledPeer = (other.landingMember?.group === group && other.landingMember?.parked == true) ||
                (isFactoryFan && other.ownerPlayerId == unit.ownerPlayerId && other.moveTarget == null &&
                    (other.landingMember?.parked == true || other.productionOrigin != null))
            if (other !== unit && other.alive && isSettledPeer) {
                val otherR = max(1.0, other.definition.movementCollision.boundingRadius)
                val reach = hardR + otherR + max(15.0, hardR * 1.20)
                if (ScreenPlane.distanceSquared(unit.position, other.position) <= reach * reach) {
                    found = true
                    return@forEachInBoundsUnordered true
                }
            }
            false
        }
        return found
    }

    fun evaluate(
        host: UnitMovementHost,
        unit: MutableUnit,
        map: MapDefinition,
        terrain: PlanningTerrain,
        goal: Position,
        desiredDirX: Double,
        desiredDirY: Double,
        maxSpeed: Double,
        delta: Double,
        convergence: CohortCoordinator.ConvergenceAdvice = CohortCoordinator.ConvergenceAdvice.NONE,
        precomputedHasTerrainLos: Boolean? = null,
    ): Decision? {
        val member = unit.landingMember ?: return null
        if (member.parked) return null
        val hardR = max(1.0, unit.definition.movementCollision.boundingRadius)
        val distToGoal = hypot(goal.x - unit.position.x, goal.y - unit.position.y)
        val geoDistToGoal = host.navigationGuidance.sampleGeodesicDistance(host, unit, terrain, unit.position, goal)
        val pool = host.landingSitesFor(member.group, map)
        val topology = pool?.pocketTopology(terrain)

        // Explicit scarce-bay claim from MixedLandingBays: check O(1) anonymous swap against any trailing
        // deeper-claimed peer of identical hull before letting exact bay arrival handle it cleanly.
        if (member.claimed != null) {
            val layer = UnitContact.layer(unit)
            if (layer != null) {
                val spatialLayer = SpatialLayer.fromContact(layer)
                val swapQueryR = hardR * 3.5 + 16.0
                val nearPeers = host.spatialIndex.queryBounds(
                    spatialLayer,
                    unit.position.x - swapQueryR, unit.position.x + swapQueryR,
                    unit.position.y - swapQueryR, unit.position.y + swapQueryR,
                    useBufferRadius = false,
                )
                for (i in 0 until nearPeers.size) {
                    val peer = nearPeers[i]
                    if (peer !== unit && SharedLandingSites.tryAnonymousSlotSwap(host, unit, peer, topology)) {
                        val swapped = unit.landingMember ?: member
                        return Decision(flankAim = null, settleNow = false, inClusterZone = true, updatedMember = swapped)
                    }
                }
            }
            return Decision(
                flankAim = null,
                settleNow = false,
                inClusterZone = distToGoal <= hardR * 3.5,
                updatedMember = member,
            )
        }

        val layer = UnitContact.layer(unit) ?: return null
        val spatialLayer = SpatialLayer.fromContact(layer)
        val isCircle = unit.definition.movementCollision is MovementCollisionShape.Circle
        val usesCircularClusterLanding = isCircle || (
            unit.definition.hardCoreCollision is MovementCollisionShape.Circle &&
                pool?.slenderBerthPlan?.hasMultiMemberBerth(unit.unitId) != true
            )
        val clusterCoreR = if (isCircle) hardR else max(1.0, unit.definition.hardCoreCollision.boundingRadius)
        val terrainShape = UnitLocomotion.terrainHull(unit, map)
        val terrainR = UnitLocomotion.terrainPassabilityRadius(unit, map.tileWidth, map.tileHeight)
        val boundR = max(terrainR, UnitLocomotion.boundaryRadius(unit))
        val mapW = map.widthTiles.toDouble() * map.tileWidth
        val mapH = map.heightTiles.toDouble() * map.tileHeight
        val maxGroupR = max(hardR, member.group.maxRadiusByMovement[UnitLocomotion.movement(unit).type] ?: hardR)
        val baseZoneR = min(340.0, max(58.0, sqrt(member.group.members.size.toDouble()) * max(max(hardR * 2.4, maxGroupR * 2.2), 20.0) + 40.0))
        val landingZoneR = if (member.group.dynamicCluster) max(baseZoneR, min(360.0, max(180.0, hardR * 22.0))) else baseZoneR
        val hullGrid = HullTerrainGrid.authorized(terrain)

        val isFactoryFan = member.group.noParkingCorridor != null
        val hasTerrainLosToGoal = precomputedHasTerrainLos
            ?: hasPassableTerrainLos(terrain, hullGrid, terrainShape, unit.position, goal, unit.heading, terrainR)

        // Check whether unit physically touches an already-settled peer of the SAME group (with clear terrain LOS to that peer).
        // This enables both large open-field perimeter contagion AND Cul-de-sac Stage A cross-corner overflow settling!
        fun touchesSettledPeerWithLos(): Boolean {
            val edgeQueryR = hardR + max(36.0, hardR * 1.25)
            val edgePeers = host.spatialIndex.queryBounds(
                spatialLayer,
                unit.position.x - edgeQueryR, unit.position.x + edgeQueryR,
                unit.position.y - edgeQueryR, unit.position.y + edgeQueryR,
                useBufferRadius = false,
            )
            for (i in 0 until edgePeers.size) {
                val other = edgePeers[i]
                if (other === unit || !other.alive) continue
                val isSettledPeer = (other.landingMember?.group === member.group && other.landingMember?.parked == true) ||
                    (isFactoryFan && other.ownerPlayerId == unit.ownerPlayerId && other.moveTarget == null &&
                        (other.landingMember?.parked == true || other.productionOrigin != null))
                if (!isSettledPeer) continue
                val otherR = max(1.0, other.definition.movementCollision.boundingRadius)
                val reach = hardR + otherR + max(15.0, hardR * 1.20)
                if (ScreenPlane.distanceSquared(unit.position, other.position) <= reach * reach &&
                    (terrainShape == null || hasPassableTerrainLos(terrain, hullGrid, terrainShape, unit.position, other.position, unit.heading, terrainR))
                ) {
                    return true
                }
            }
            return false
        }

        val overflowCrossCorner = if (!hasTerrainLosToGoal) {
            val withinOverflowHorizon = isFactoryFan || geoDistToGoal <= landingZoneR * 1.35 ||
                (topology != null && topology.hasPocket && topology.isReachable(unit.position))
            withinOverflowHorizon && touchesSettledPeerWithLos()
        } else false

        if (!hasTerrainLosToGoal && !overflowCrossCorner) {
            val clean = if (member.flankSign != 0 || member.lowProgressTicks != 0L || member.bestDistToGoal.isFinite()) {
                member.copy(flankSign = 0, lowProgressTicks = 0L, bestDistToGoal = Double.POSITIVE_INFINITY)
            } else member
            return Decision(flankAim = null, settleNow = false, inClusterZone = false, updatedMember = clean)
        }

        if (hasTerrainLosToGoal && distToGoal > landingZoneR) {
            if (!touchesSettledPeerWithLos()) {
                val clean = if (member.flankSign != 0 || member.lowProgressTicks != 0L || member.bestDistToGoal.isFinite()) {
                    member.copy(flankSign = 0, lowProgressTicks = 0L, bestDistToGoal = Double.POSITIVE_INFINITY)
                } else member
                return Decision(flankAim = null, settleNow = false, inClusterZone = false, updatedMember = clean)
            }
        }

        val inNoParkingCorridor = usesCircularClusterLanding && member.group.noParkingCorridor?.contains(unit.position, hardR) == true
        // For no-rally factory fan units still clear of their own outer fan slot, do not hijack steering
        // while they are actively moving toward their assigned fan slot; only engage settling once inside
        // their own slot neighborhood or genuinely slowed/stalled outside the factory doorway.
        if (isFactoryFan && usesCircularClusterLanding && !inNoParkingCorridor &&
            distToGoal > max(28.0, hardR * 4.5) && abs(unit.speed) > max(0.25, 0.35 * maxSpeed)
        ) {
            val progressedFan = updateRadialProgressTicks(member, distToGoal, delta)
            if (progressedFan.lowProgressTicks < HIGH_SPEED_STALL_TICKS * 2) {
                return Decision(flankAim = null, settleNow = false, inClusterZone = false, updatedMember = progressedFan)
            }
        }
        var cachedPoseLegal: Boolean? = null
        fun poseLegalNow(): Boolean = cachedPoseLegal ?: canSettleAtPose(
            host, unit, mapW, mapH, boundR, terrainShape, hullGrid, spatialLayer,
        ).also { cachedPoseLegal = it }
        var cachedInThroat: Boolean? = null
        fun inThroatNow(): Boolean = cachedInThroat ?: (inNoParkingCorridor ||
            isPluggingBottleneckThroat(host, unit, map, terrain, member.group, goal, hardR, maxGroupR, geoDistToGoal, spatialLayer) ||
            (topology != null && topology.hasPocket &&
                isPluggingFillingPocketMouth(host, unit, topology, member.group, hardR, spatialLayer))).also {
            cachedInThroat = it
        }

        // Advance direction: use direct goal vector when straight LOS exists; use geodesic flow direction around corners!
        val flowDir = if (!hasTerrainLosToGoal) host.navigationGuidance.sampleFlowDirection(host, unit, terrain, goal) else null
        val gdx = when {
            !hasTerrainLosToGoal && flowDir != null -> flowDir.first
            distToGoal > 1e-5 -> (goal.x - unit.position.x) / distToGoal
            else -> desiredDirX
        }
        val gdy = when {
            !hasTerrainLosToGoal && flowDir != null -> flowDir.second
            distToGoal > 1e-5 -> (goal.y - unit.position.y) / distToGoal
            else -> desiredDirY
        }

        // 0. Slender capsule parallel berths (ADR-018 / SPEC §4.1.3 / ENG-P020-001):
        // Guide >= 2 slender capsules in open group moves into side-by-side parallel berths aligned with
        // the group approach heading instead of converging onto a single point.
        if (!isCircle && unit.nearestMoveTarget == null && !isFactoryFan && hasTerrainLosToGoal) {
            pool?.slenderBerthPlan?.lockTerminalApproachIfNeeded(unit, goal, topology, host.units)
            val berthPose = pool?.slenderBerthPlan?.resolveBerthPose(
                unit.unitId, goal, hullGrid, unit.definition.movementCollision,
            )
            if (berthPose != null) {
                val (berthPos, berthHeading) = berthPose
                val bDx = berthPos.x - unit.position.x
                val bDy = berthPos.y - unit.position.y
                val bDist = hypot(bDx, bDy)
                val progressed = updateRadialProgressTicks(member, bDist, delta).copy(flankSign = 0)
                val berthCaptureR = max(8.5, min(host.movementContract.targetRadius, hardR * 0.42))
                val fwd = ScreenPlane.displacement(berthHeading, 1.0)
                if (bDist <= berthCaptureR) {
                    if (poseLegalNow() && !inThroatNow()) {
                        return Decision(flankAim = null, settleNow = true, inClusterZone = true, updatedMember = progressed)
                    }
                }
                // Lead-in approach aim so the capsule enters its parallel berth already aligned with berthHeading
                val rightX = -fwd.y
                val rightY = fwd.x
                val latErr = abs(bDx * rightX + bDy * rightY)
                val alongToBerth = bDx * fwd.x + bDy * fwd.y
                val approachAim = if (latErr > 8.0 && alongToBerth > latErr * 0.8) {
                    val leadBack = min(alongToBerth * 0.45, max(18.0, hardR * 0.85))
                    val candLead = Position(berthPos.x - fwd.x * leadBack, berthPos.y - fwd.y * leadBack)
                    if (UnitContact.poseFits(unit.definition.movementCollision, candLead, berthHeading, hullGrid)) candLead else berthPos
                } else {
                    berthPos
                }
                if (poseLegalNow() && !inThroatNow() &&
                    ((bDist <= hardR * 2.4 && progressed.lowProgressTicks >= SETTLE_STALL_TICKS) ||
                        progressed.lowProgressTicks >= HIGH_SPEED_STALL_TICKS)
                ) {
                    return Decision(flankAim = null, settleNow = true, inClusterZone = true, updatedMember = progressed)
                }
                return Decision(flankAim = approachAim, settleNow = false, inClusterZone = bDist <= hardR * 2.5, updatedMember = progressed)
            }
        }

        // 1. Core seed direct arrival: lead unit(s) reaching the core center settle accurately on goal.
        // Nearest-reachable redirects settle at exact hull-contact precision via StrictCapture;
        // rectangular hulls already covering the click within positional capture radius avoid spurious rotation.
        val coreCaptureR = when {
            isCircle && unit.nearestMoveTarget != null -> 0.000001
            !isCircle && unit.nearestMoveTarget == null -> max(7.0, host.movementContract.targetRadius)
            else -> max(1.5, host.movementContract.targetRadius)
        }
        if (hasTerrainLosToGoal && distToGoal <= coreCaptureR && poseLegalNow()) {
            if (!inThroatNow()) {
                return Decision(flankAim = null, settleNow = true, inClusterZone = true, updatedMember = member)
            }
            val probeStep = if (isCircle) max(hardR * 1.4, 9.5) else max(clusterCoreR * 1.35, 9.5)
            val escapeCap = max(16.0, hardR * 2.8)
            val canEscapeLeft = probeFlank(
                host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                distDeltaCap = escapeCap, inwardWeight = 0.0,
            ) != null
            val canEscapeRight = probeFlank(
                host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                distDeltaCap = escapeCap, inwardWeight = 0.0,
            ) != null
            if (!canEscapeLeft && !canEscapeRight) {
                return Decision(flankAim = null, settleNow = true, inClusterZone = true, updatedMember = member)
            }
        }

        // 2. O(1) spatial neighborhood inspection around the unit.
        val queryR = hardR + max(36.0, hardR * 1.25)
        val neighbors = host.spatialIndex.queryBounds(
            spatialLayer,
            unit.position.x - queryR, unit.position.x + queryR,
            unit.position.y - queryR, unit.position.y + queryR,
            useBufferRadius = false,
        )

        var hasRealSettledCore = false
        var connectedToSettledCore = hasTerrainLosToGoal && usesCircularClusterLanding &&
            member.group.noParkingCorridor == null && distToGoal <= max(6.5, hardR * 1.15)
        var frontBlockedByStationary = false
        var anySettledNearby = false
        var touchingCoreSeed = false
        for (i in 0 until neighbors.size) {
            val other = neighbors[i]
            if (other === unit || !other.alive) continue
            val isSettledPeer = (other.landingMember?.group === member.group && other.landingMember?.parked == true) ||
                (isFactoryFan && other.ownerPlayerId == unit.ownerPlayerId && other.moveTarget == null &&
                    (other.landingMember?.parked == true || other.productionOrigin != null))
            val isStationary = other.moveTarget == null
            if (!isSettledPeer && !isStationary) continue
            if (!host.knowsRouteOccupant(unit, other)) continue
            if (isSettledPeer) anySettledNearby = true
            val otherR = max(1.0, other.definition.movementCollision.boundingRadius)
            val reach = hardR + otherR + max(15.0, hardR * 1.20)
            val ox = other.position.x - unit.position.x
            val oy = other.position.y - unit.position.y
            val distSq = ox * ox + oy * oy
            if (distSq > reach * reach) continue
            val otherDistToGoal = hypot(goal.x - other.position.x, goal.y - other.position.y)
            val countsAsCore = if (isFactoryFan) isSettledPeer else (isSettledPeer || (isStationary && otherDistToGoal < distToGoal - 0.5))
            val countsAsBlocker = if (isFactoryFan) isSettledPeer else isStationary
            if (!countsAsCore && !countsAsBlocker) continue
            if (terrainShape != null && !hasPassableTerrainLos(terrain, hullGrid, terrainShape, unit.position, other.position, unit.heading, terrainR)) {
                continue
            }
            val dist = sqrt(distSq)
            if (countsAsCore) {
                hasRealSettledCore = true
                connectedToSettledCore = true
                if (hasTerrainLosToGoal && otherDistToGoal <= otherR + 6.0 && dist <= hardR + otherR + max(8.0, hardR * 0.75)) {
                    touchingCoreSeed = true
                }
            }
            if (countsAsBlocker && dist > 1e-5) {
                val fwd = (ox * gdx + oy * gdy) / dist
                val lat = abs(ox * gdy - oy * gdx)
                if (fwd >= 0.25 && lat <= hardR + otherR + 4.0) {
                    frontBlockedByStationary = true
                } else if (overflowCrossCorner && isSettledPeer) {
                    // Around a pocket wall corner, check blocking along Euclidean mouth/goal direction too
                    val ex = (goal.x - unit.position.x) / max(1e-5, distToGoal)
                    val ey = (goal.y - unit.position.y) / max(1e-5, distToGoal)
                    val eFwd = (ox * ex + oy * ey) / dist
                    if (eFwd >= 0.25) frontBlockedByStationary = true
                }
            }
        }

        val inClusterZone = connectedToSettledCore || anySettledNearby || (hasTerrainLosToGoal && distToGoal <= max(28.0, hardR * 2.8))
        val progressMetric = if (hasTerrainLosToGoal) distToGoal else geoDistToGoal

        // ENG-P017-009: Zero-seed convergence nucleation inside the basin.
        // Never reset `lowProgressTicks` when nudged past 6.5px by moving teammates, and never launch
        // high-speed tangential `probeFlank` around an empty core (settledCount == 0).
        val inZeroSeedBasin = !hasRealSettledCore && !isFactoryFan && usesCircularClusterLanding && hasTerrainLosToGoal &&
            convergence.inConvergenceBasin && !convergence.hasSettledSeed
        if (inZeroSeedBasin && !frontBlockedByStationary) {
            val holdR = max(hardR * 4.5, 52.0)
            val coreNucleationR = max(hardR * 2.4, 26.0)
            if (distToGoal <= holdR) {
                val progressed = updateRadialProgressTicks(member, progressMetric, delta).copy(flankSign = 0)
                val lowSpd = abs(unit.speed) <= max(0.22, 0.35 * maxSpeed)
                val leaderArchLocked = convergence.isNucleationLeader && convergence.inwardSqueezed &&
                    progressed.lowProgressTicks >= ZERO_SEED_NUCLEATION_TICKS
                val canNucleateHere = convergence.inwardSqueezed && (
                    leaderArchLocked || (distToGoal <= coreNucleationR && (
                        (convergence.isNucleationLeader && (lowSpd && progressed.lowProgressTicks >= 4L || progressed.lowProgressTicks >= ZERO_SEED_NUCLEATION_TICKS)) ||
                            progressed.lowProgressTicks >= ZERO_SEED_NUCLEATION_TICKS ||
                            (distToGoal <= max(6.5, hardR * 1.15) && progressed.lowProgressTicks >= 4L && lowSpd)
                        ))
                    ) && poseLegalNow() && !inThroatNow()
                return Decision(
                    flankAim = null,
                    settleNow = canNucleateHere,
                    inClusterZone = inClusterZone || distToGoal <= max(hardR * 3.5, 38.0),
                    updatedMember = progressed,
                )
            }
        }

        val stalledInExteriorFan = isFactoryFan && !inNoParkingCorridor &&
            (abs(unit.speed) <= 0.20 * maxSpeed || member.lowProgressTicks >= HIGH_SPEED_STALL_TICKS)
        // Not blocked by any stationary core yet: keep driving straight toward goal!
        if (!connectedToSettledCore && !frontBlockedByStationary && !stalledInExteriorFan) {
            val nextBest = min(member.bestDistToGoal, progressMetric)
            val updated = if (member.flankSign != 0 || member.lowProgressTicks != 0L || member.bestDistToGoal != nextBest) {
                member.copy(flankSign = 0, lowProgressTicks = 0L, bestDistToGoal = nextBest)
            } else member
            return Decision(flankAim = null, settleNow = false, inClusterZone = inClusterZone, updatedMember = updated)
        }

        // Update monotone radial/geodesic progress tracker: orbiting at constant radius does NOT reset lowProgressTicks!
        val progressed = updateRadialProgressTicks(member, progressMetric, delta)
        val poseLegal = poseLegalNow()
        val inThroat = inThroatNow()

        // 3. True capsule-core hulls without active parallel berths: settle cleanly adjacent to settled core at legal pose.
        if (!usesCircularClusterLanding) {
            val updated = progressed.copy(flankSign = 0)
            val lowSpdRect = abs(unit.speed) <= 0.30 * maxSpeed
            val throatFallback = !inNoParkingCorridor && inThroat &&
                (lowSpdRect || isFactoryFan) && updated.lowProgressTicks >= THROAT_DEADLOCK_SETTLE_TICKS
            val blockedOrStalled = (frontBlockedByStationary && (lowSpdRect || updated.lowProgressTicks >= SETTLE_STALL_TICKS)) ||
                (lowSpdRect && updated.lowProgressTicks >= SETTLE_STALL_TICKS) ||
                updated.lowProgressTicks >= HIGH_SPEED_STALL_TICKS
            val canSettle = !inNoParkingCorridor && (connectedToSettledCore || stalledInExteriorFan) &&
                poseLegal && (!inThroat || throatFallback) && blockedOrStalled
            return Decision(flankAim = null, settleNow = canSettle, inClusterZone = true, updatedMember = updated)
        }

        // 4. Continuous tangential flank sliding check (for circular units):
        // Never trigger empty-core tangential flanking when no settled/stationary core body exists yet!
        var chosenSign = 0
        var chosenAim: Position? = null
        val inExteriorOverflow = overflowCrossCorner ||
            (topology != null && topology.hasPocket && !topology.isInteriorAt(unit.position) && connectedToSettledCore)
        val fanOutMode = isFactoryFan && inNoParkingCorridor
        if ((hasRealSettledCore || inThroat || fanOutMode) && (!touchingCoreSeed || inThroat || fanOutMode)) {
            val probeStep = if (isCircle) max(hardR * 1.4, 9.5) else max(clusterCoreR * 1.35, 9.5)
            val flankDistAllowance = when {
                inNoParkingCorridor -> Double.POSITIVE_INFINITY
                isFactoryFan -> max(20.0, hardR * 3.2)
                inThroat -> max(16.0, hardR * 2.8)
                inExteriorOverflow -> max(14.0, hardR * 2.0)
                isCircle -> -1.0
                else -> clusterCoreR * 0.15
            }
            val leftFlank = when {
                inNoParkingCorridor -> probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.50,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.22,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.0,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.22, useHardCoreGap = true,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.0, useHardCoreGap = true,
                )
                isFactoryFan -> probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.28,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.05,
                )
                inThroat -> probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = -0.22,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.0,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = -0.22, useHardCoreGap = true,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.0, useHardCoreGap = true,
                )
                inExteriorOverflow -> probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.08,
                )
                else -> probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.352,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.352, useHardCoreGap = true,
                ) ?: if (distToGoal > hardR * 3.5) {
                    probeFlank(
                        host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                        spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                        distDeltaCap = hardR * 0.45, inwardWeight = 0.12,
                    ) ?: probeFlank(
                        host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                        spatialLayer, goal, distToGoal, gdx, gdy, sign = -1, probeStep = probeStep,
                        distDeltaCap = hardR * 0.45, inwardWeight = 0.12, useHardCoreGap = true,
                    )
                } else null
            }
            val rightFlank = when {
                inNoParkingCorridor -> probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.50,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.22,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.0,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.22, useHardCoreGap = true,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.0, useHardCoreGap = true,
                )
                isFactoryFan -> probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.28,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.05,
                )
                inThroat -> probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = -0.22,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.0,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = -0.22, useHardCoreGap = true,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.0, useHardCoreGap = true,
                )
                inExteriorOverflow -> probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.08,
                )
                else -> probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.352,
                ) ?: probeFlank(
                    host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                    spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                    distDeltaCap = flankDistAllowance, inwardWeight = 0.352, useHardCoreGap = true,
                ) ?: if (distToGoal > hardR * 3.5) {
                    probeFlank(
                        host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                        spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                        distDeltaCap = hardR * 0.45, inwardWeight = 0.12,
                    ) ?: probeFlank(
                        host, unit, terrain, hullGrid, mapW, mapH, boundR, terrainShape, terrainR, hardR,
                        spatialLayer, goal, distToGoal, gdx, gdy, sign = +1, probeStep = probeStep,
                        distDeltaCap = hardR * 0.45, inwardWeight = 0.12, useHardCoreGap = true,
                    )
                } else null
            }
            when {
                leftFlank != null && rightFlank != null -> {
                    chosenSign = when {
                        member.flankSign == -1 -> -1
                        member.flankSign == +1 -> +1
                        isFactoryFan -> if ((unit.updateKey.hashCode() and 1) == 0) +1 else -1
                        inExteriorOverflow -> if ((unit.unitId.hashCode() and 1) == 0) +1 else -1
                        leftFlank.second + 0.5 < rightFlank.second -> -1
                        rightFlank.second + 0.5 < leftFlank.second -> +1
                        (unit.unitId.hashCode() and 1) == 0 -> +1
                        else -> -1
                    }
                    chosenAim = if (chosenSign < 0) leftFlank.first else rightFlank.first
                }
                leftFlank != null -> {
                    chosenSign = -1
                    chosenAim = leftFlank.first
                }
                rightFlank != null -> {
                    chosenSign = +1
                    chosenAim = rightFlank.first
                }
            }
        }

        val updated = progressed.copy(flankSign = chosenSign)

        val lowSpeed = abs(unit.speed) <= max(0.22, 0.35 * maxSpeed)
        val factoryCorridorDeadlocked = isFactoryFan && inNoParkingCorridor &&
            ((lowSpeed || frontBlockedByStationary) && updated.lowProgressTicks >= THROAT_DEADLOCK_SETTLE_TICKS ||
                updated.lowProgressTicks >= THROAT_DEADLOCK_SETTLE_TICKS * 2)
        // If an open flank exists AND unit has not stalled radially/geodesically for the settle window, slide into the wing!
        val flankWindow = if (inExteriorOverflow) OVERFLOW_STALL_TICKS else SETTLE_STALL_TICKS
        if (chosenAim != null && !factoryCorridorDeadlocked && (inThroat || updated.lowProgressTicks < flankWindow)) {
            return Decision(
                flankAim = chosenAim,
                settleNow = false,
                inClusterZone = true,
                updatedMember = updated,
            )
        }

        // 5. Anti-throat-plugging contagious settling & Cul-de-sac Stage A Saturation Overflow Cascade:
        val throatSaturatedExit = inThroat && (chosenAim == null || factoryCorridorDeadlocked) &&
            (lowSpeed || frontBlockedByStationary || inNoParkingCorridor) &&
            updated.lowProgressTicks >= THROAT_DEADLOCK_SETTLE_TICKS
        val overflowCascadeReady = overflowCrossCorner && !inThroat && (
            (frontBlockedByStationary && (lowSpeed || updated.lowProgressTicks >= 8L)) ||
                updated.lowProgressTicks >= OVERFLOW_STALL_TICKS
            )
        val openSettleReady = !inThroat && (
            (frontBlockedByStationary && chosenAim == null && (lowSpeed || updated.lowProgressTicks >= 6L)) ||
                ((lowSpeed || frontBlockedByStationary) && updated.lowProgressTicks >= SETTLE_STALL_TICKS) ||
                updated.lowProgressTicks >= HIGH_SPEED_STALL_TICKS
            )
        val readyToSettle = (connectedToSettledCore || factoryCorridorDeadlocked) && poseLegal &&
            ((!inNoParkingCorridor && (openSettleReady || overflowCascadeReady)) || throatSaturatedExit)
        return Decision(
            flankAim = if (readyToSettle) null else chosenAim,
            settleNow = readyToSettle,
            inClusterZone = true,
            updatedMember = updated,
        )
    }

}

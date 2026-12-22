package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.EnvelopeMode
import com.rustedwarfare.reforge.core.sim.tactics.approach
import com.rustedwarfare.reforge.core.sim.immutable

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 2D local velocity avoidance and differential kinematics deep module (ADR-012 / ENG-P016-006 / ENG-P016-009C).
 *
 * Strictly enforces **zero upper-command special-casing**:
 * - Never reads `landingMember`, `groupMoveReservation`, group size, shared-target identity, or scene IDs.
 * - Never reads mutable peer `MutableUnit` state (`host.units[...]`) during step iteration; all neighbor poses,
 *   velocities, anchored/displaceable flags, and hull shapes come strictly from the step-start frozen snapshot
 *   ([FrozenSpatialUnit]), guaranteeing mathematical invariance to unit update order.
 * - Never uses blanket `passthrough` bypasses to disable static wall half-planes or ORCA car-following inside
 *   passages or near peers; upstream orchestration communicates only abstract kinematic/geometric parameters
 *   (`terminalDockingWeight`, `ignoredContactUnitId`, `engagementArcCenter`, `engagementArcRadius`).
 * - Uses reusable thread-local scratch buffers + `WorldSpatialIndex.queryFrozenTopKInto` for near-zero
 *   steady-state heap allocation at 60Hz.
 */
internal object LocomotionModule {
    internal const val EPS = 1e-7
    internal const val TOP_K_NEIGHBORS = 24
    internal const val OPEN_WATER_ADAPTIVE_NEIGHBORS = 8
    internal const val OPEN_WATER_MIN_RINGS = 4
    internal const val TOP_K_OPPOSING = 8
    internal const val MAX_WALL_TILES_RADIUS = 2

    /** 2D vector in ScreenPlane coordinates (x-right, y-down). */
    internal data class Vec2(private var horizontal: Double, private var vertical: Double) {
        val x get() = horizontal
        val y get() = vertical

        // Only this holder can overwrite its own vector. Values returned by
        // operators, ZERO and published solve results never use a holder.
        class Buffer {
            private val vector = Vec2(0.0, 0.0)
            fun set(x: Double, y: Double): Vec2 {
                vector.horizontal = x
                vector.vertical = y
                return vector
            }
        }

        operator fun plus(o: Vec2) = Vec2(x + o.x, y + o.y)
        operator fun minus(o: Vec2) = Vec2(x - o.x, y - o.y)
        operator fun times(s: Double) = Vec2(x * s, y * s)
        fun dot(o: Vec2): Double = x * o.x + y * o.y
        /** 2D cross product (a.x * b.y - a.y * b.x) in ScreenPlane (x-right, y-down). */
        fun det(o: Vec2): Double = x * o.y - y * o.x
        fun lengthSq(): Double = x * x + y * y
        fun length(): Double = sqrt(x * x + y * y)
        fun normalized(): Vec2 {
            val len = length()
            return if (len > EPS) Vec2(x / len, y / len) else ZERO
        }

        companion object {
            val ZERO = Vec2(0.0, 0.0)
            fun fromHeading(headingDeg: Double, magnitude: Double = 1.0): Vec2 {
                val rad = Math.toRadians(headingDeg)
                return Vec2(sin(rad) * magnitude, -cos(rad) * magnitude)
            }
        }
    }

    /**
     * Directed half-plane constraint in 2D velocity space.
     * Feasible region: (v - point) dot normal >= 0.
     */
    internal data class HalfPlane(
        val point: Vec2,
        val normal: Vec2,
        val direction: Vec2 = Vec2(normal.y, -normal.x),
    ) {
        fun signedMargin(v: Vec2): Double = (v - point).dot(normal)
    }

    /** Self-contained immutable locomotion solve output for one step. */
    internal data class SolveResult(
        val applied: Boolean,
        val solvedVelocity: Vec2,
        val targetHeadingDeg: Double,
        val speedTarget: Double,
        val requestedFraction: Double,
        val neighborCount: Int,
        val wallConstraintCount: Int,
        val used3dFallback: Boolean,
        val headingErrorDeg: Double,
        val nextAvoidHeadingDeg: Double?,
        val lpSolved: Boolean = false,
    )

    /** Dimensionless kinematic scale derived purely from unit geometry and movement profile. */
    internal class KinematicScale(
        var hardRadius: Double = 1.0,
        var terrainRadius: Double = 0.0,
        var bufferRadius: Double = 1.0,
        var maxSpeed: Double = 0.05,
        var maxTurnDegPerTick: Double = 0.2,
        var deceleration: Double = 0.02,
        var brakingDistance: Double = 0.0,
        var perceptionRadius: Double = 5.5,
        var timeHorizon: Double = 10.0,
        var wallTimeHorizon: Double = 3.0,
        var comfortSpacing: Double = 1.45,
    ) {
        fun populateFrom(
            unit: MutableUnit,
            movement: MovementProfile,
            maxSpeed: Double,
            tileWidth: Int = 20,
            tileHeight: Int = 20,
        ): KinematicScale {
            val hard = max(1.0, unit.definition.movementCollision.boundingRadius)
            val terrainR = max(0.0, UnitLocomotion.terrainPassabilityRadius(unit, tileWidth, tileHeight))
            val buf = max(hard, unit.definition.bufferBoundingRadius)
            val vMax = max(0.05, maxSpeed)
            val turnDeg = max(0.2, movement.maxTurnSpeed)
            val decel = max(0.02, movement.moveDecelerationSpeed) * vMax
            val brakeDist = (vMax * vMax) / (2.0 * decel)
            val turnRadius = if (turnDeg > 0.05) vMax / Math.toRadians(turnDeg) else hard * 2.0
            val baseTau = clamp(
                (2.4 * hard + 0.8 * brakeDist) / vMax + 0.35 * min(turnRadius / vMax, 25.0),
                10.0,
                55.0,
            )
            val wallTau = clamp(baseTau * 0.25, 3.0, 9.0)
            val perception = max(
                5.5 * hard,
                min(16.0 * hard, 2.5 * hard + 1.35 * vMax * baseTau + 0.6 * brakeDist),
            )
            val comfort = max(buf * 1.15, hard * 1.45)
            this.hardRadius = hard
            this.terrainRadius = terrainR
            this.bufferRadius = buf
            this.maxSpeed = vMax
            this.maxTurnDegPerTick = turnDeg
            this.deceleration = decel
            this.brakingDistance = brakeDist
            this.perceptionRadius = perception
            this.timeHorizon = baseTau
            this.wallTimeHorizon = wallTau
            this.comfortSpacing = comfort
            return this
        }

        companion object {
            fun from(
                unit: MutableUnit,
                movement: MovementProfile,
                maxSpeed: Double,
                tileWidth: Int = 20,
                tileHeight: Int = 20,
            ): KinematicScale = KinematicScale().populateFrom(unit, movement, maxSpeed, tileWidth, tileHeight)
        }
    }

    internal class WallCand {
        var dist: Double = 0.0
        var plane: HalfPlane = DUMMY_PLANE
    }

    internal class Scratch {
        val direction = Vec2.Buffer()
        val lateral = Vec2.Buffer()
        val preferred = Vec2.Buffer()
        val velocity = Vec2.Buffer()
        val scale: KinematicScale = KinematicScale()
        val neighborSlots: IntArray = IntArray(TOP_K_NEIGHBORS)
        val neighborsDistSq: DoubleArray = DoubleArray(TOP_K_NEIGHBORS)
        val opposingSlots: IntArray = IntArray(TOP_K_OPPOSING)
        val opposingDistSq: DoubleArray = DoubleArray(TOP_K_OPPOSING)
        val airPeerSlots: IntArray = IntArray(24)
        val airDistSq: DoubleArray = DoubleArray(24)
        val wallCands: Array<WallCand> = Array(49) { WallCand() }
        val wallLines: ArrayList<HalfPlane> = ArrayList(16)
        val dynamicLines: ArrayList<HalfPlane> = ArrayList(TOP_K_NEIGHBORS)
        val dynamicPushable: BooleanArray = BooleanArray(TOP_K_NEIGHBORS)
        // Zero-allocation primitive dynamic ORCA plane buffers (eliminates Vec2 & HalfPlane boxing in hot loop)
        val dynPx: DoubleArray = DoubleArray(TOP_K_NEIGHBORS)
        val dynPy: DoubleArray = DoubleArray(TOP_K_NEIGHBORS)
        val dynNx: DoubleArray = DoubleArray(TOP_K_NEIGHBORS)
        val dynNy: DoubleArray = DoubleArray(TOP_K_NEIGHBORS)
        val dynDx: DoubleArray = DoubleArray(TOP_K_NEIGHBORS)
        val dynDy: DoubleArray = DoubleArray(TOP_K_NEIGHBORS)
        var dynCount: Int = 0
        val allLines: ArrayList<HalfPlane> = ArrayList(32)
        val projLines: ArrayList<HalfPlane> = ArrayList(32)
        // Zero-allocation primitive LP buffers
        val lpPx: DoubleArray = DoubleArray(64)
        val lpPy: DoubleArray = DoubleArray(64)
        val lpNx: DoubleArray = DoubleArray(64)
        val lpNy: DoubleArray = DoubleArray(64)
        val lpDx: DoubleArray = DoubleArray(64)
        val lpDy: DoubleArray = DoubleArray(64)
        val projPx: DoubleArray = DoubleArray(64)
        val projPy: DoubleArray = DoubleArray(64)
        val projNx: DoubleArray = DoubleArray(64)
        val projNy: DoubleArray = DoubleArray(64)
        val projDx: DoubleArray = DoubleArray(64)
        val projDy: DoubleArray = DoubleArray(64)
        val lpOutXY: DoubleArray = DoubleArray(2)
        val lpOut: Array<Vec2> = Array(1) { Vec2.ZERO }
        // Reusable scalar accumulators for split solveGroundLocomotion phases (zero allocation)
        val spinePairOut: DoubleArray = DoubleArray(4)
        var sepX: Double = 0.0
        var sepY: Double = 0.0
        var strongSepX: Double = 0.0
        var strongSepY: Double = 0.0
        var rightShift: Double = 0.0
        var overtakeShift: Double = 0.0
        var activeDynamicConstraints: Int = 0
        var hasExistingHardOverlap: Boolean = false
        var hasDirectImmovableContact: Boolean = false
        var hasClosePushableBlocker: Boolean = false
        var clusterOutwardSign: Double = 1.0
        var ownLeftClear: Double = 0.0
        var ownRightClear: Double = 0.0
        var pairSpanState: Int = 0
    }

    internal val DUMMY_PLANE = HalfPlane(Vec2.ZERO, Vec2(1.0, 0.0))
    internal val scratchPool: ThreadLocal<Scratch> = ThreadLocal.withInitial { Scratch() }

    /**
     * Solves 2D local velocity avoidance + differential steering intent for a single ground/water/hover
     * unit during active locomotion (`MOVE`, `PATROL`, approach legs of `ATTACK`/`BUILD`/`RECLAIM`).
     */
    fun solveGroundLocomotion(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        movement: MovementProfile,
        desiredTarget: Position,
        baseSpeedTarget: Double,
        maximumSpeed: Double,
        finalPoint: Boolean,
        delta: Double,
        terminalDockingWeight: Double = 0.0,
        ignoredContactUnitId: String? = null,
        engagementArcCenter: Position? = null,
        engagementArcRadius: Double = 0.0,
        protectedClusterKey: Any? = null,
        skipCustomPolicy: Boolean = false,
    ): SolveResult {
        if (maximumSpeed <= EPS || delta <= 0.0 ||
            (unit.factoryExitPhasing && unit.phasingCenterInBuilding && protectedClusterKey == null)
        ) {
            return passthrough(unit, desiredTarget, baseSpeedTarget, maximumSpeed)
        }
        val config = host.kinematicsConfig
        if (!config.enableOrca && !config.enableSoftSeparation) {
            return passthrough(unit, desiredTarget, baseSpeedTarget, maximumSpeed)
        }
        val collision = unit.definition.movementCollision
        if (collision.boundingRadius <= 0.0) {
            return passthrough(unit, desiredTarget, baseSpeedTarget, maximumSpeed)
        }
        val contactLayer = UnitContact.layer(unit)
            ?: return passthrough(unit, desiredTarget, baseSpeedTarget, maximumSpeed)
        val spatialLayer = SpatialLayer.fromContact(contactLayer)
        val scratch = scratchPool.get()
        val scale = scratch.scale.populateFrom(unit, movement, maximumSpeed, terrain.tileWidth, terrain.tileHeight)
        val dockingFade = clamp(1.0 - clamp(terminalDockingWeight, 0.0, 1.0), 0.0, 1.0)

        val toTargetX = desiredTarget.x - unit.position.x
        val toTargetY = desiredTarget.y - unit.position.y
        val distToTarget = sqrt(toTargetX * toTargetX + toTargetY * toTargetY)
        if (distToTarget <= EPS) {
            return passthrough(unit, desiredTarget, 0.0, maximumSpeed)
        }
        val desiredX = toTargetX / distToTarget
        val desiredY = toTargetY / distToTarget

        // When PassageAdmission has granted single-lane right-of-way (`admitted == true` in a lane too narrow
        // for two hulls), never disable ORCA or static wall half-planes via `passthrough`; instead, filter out
        // opposing/waiting mouth peers per-neighbor while preserving full 2D ORCA car-following behind same-lane
        // front vehicles and all static terrain wall half-planes.
        val admittedEntry = unit.passageEntry
        val admittedOutletDepth = if (admittedEntry != null && admittedEntry.entered) {
            admittedEntry.passage.mouths[1 - admittedEntry.side].depth(unit.position)
        } else -1.0
        val isAdmittedSingleLane = admittedEntry != null &&
            admittedEntry.admitted &&
            admittedEntry.passage.width < 3.6 * scale.hardRadius &&
            admittedOutletDepth < scale.hardRadius * 0.5

        host.spatialIndex.ensureFrozenReady()
        val soa = host.spatialIndex.soaSnapshot()
        val ownSlot = host.spatialIndex.navSlotOf(unit.unitId)
        val queryRadius = scale.perceptionRadius + scale.hardRadius * 2.0

        val customPolicy = host.localAvoidancePolicy
        if (!skipCustomPolicy && customPolicy != null && ownSlot >= 0) {
            val soaView = NavStepSoAReadOnlyAdapter(host, soa, terrain, primarySlot = ownSlot)
            val desiredSpeedNow = min(maximumSpeed, max(0.0, baseSpeedTarget))
            val localClear = soaView.localClearanceWorld(ownSlot)
            val req = LocalAvoidanceRequest(
                navSlot = ownSlot,
                unitId = unit.unitId,
                ownerPlayerId = unit.ownerPlayerId,
                teamId = soaView.teamId(ownSlot),
                contactLayer = soaView.contactLayer(ownSlot),
                posX = soa.posX[ownSlot],
                posY = soa.posY[ownSlot],
                headingDeg = soa.heading[ownSlot],
                velX = soa.velX[ownSlot],
                velY = soa.velY[ownSlot],
                desiredTargetX = desiredTarget.x,
                desiredTargetY = desiredTarget.y,
                desiredVelX = desiredX * desiredSpeedNow,
                desiredVelY = desiredY * desiredSpeedNow,
                desiredSpeed = desiredSpeedNow,
                maxSpeed = maximumSpeed,
                delta = delta,
                finalPoint = finalPoint,
                terminalDockingWeight = terminalDockingWeight,
                allConnectedInRadius = soaView.isAllConnectedInRadius(ownSlot, queryRadius),
                altEscortActive = soa.isAltEscortActive(ownSlot),
                localClearanceWorld = localClear,
                queryRadius = queryRadius,
                soa = soaView,
                config = config,
            )
            val override = customPolicy.computeVelocity(req)
            if (override != null) {
                return solveResultFromPolicyVelocity(unit, override, maximumSpeed)
            }
        }

        val desiredDir = scratch.direction.set(desiredX, desiredY)
        // Bounded closing-time opposing-flow lookahead query (fog-of-war isolated, capped to avoid map-wide scans).
        val opposingLookahead = clamp(
            max(scale.perceptionRadius * 1.65, 2.0 * maximumSpeed * scale.timeHorizon * 1.85),
            scale.perceptionRadius,
            max(185.0, scale.hardRadius * 24.0),
        )
        val opposingChecked = !unit.factoryExitPhasing && distToTarget > scale.hardRadius * 4.0 && dockingFade > 0.25
        val opposingCount = if (opposingChecked) {
            queryOpposingLookahead(host, unit, ownSlot, soa, terrain, spatialLayer, opposingLookahead, maximumSpeed, desiredDir, scale.hardRadius, scratch)
        } else 0

        val baseNeighborLimit = config.orcaMaxNeighbors.coerceIn(1, TOP_K_NEIGHBORS)
        val noOpposingTraffic = if (opposingChecked) {
            opposingCount == 0
        } else {
            !unit.factoryExitPhasing && !host.spatialIndex.mightHaveOpposingMover(spatialLayer, desiredDir.x, desiredDir.y, -0.25)
        }
        val effectiveNeighborLimit = if (config.adaptiveOpenWaterNeighbors &&
            noOpposingTraffic &&
            !finalPoint &&
            terminalDockingWeight <= 0.05 &&
            unit.hardContactLimitedTicks == 0L &&
            abs(unit.speed) >= 0.55 * maximumSpeed &&
            isOpenWaterAdaptiveCandidate(host, unit, ownSlot, soa, terrain, spatialLayer, queryRadius)
        ) {
            min(baseNeighborLimit, OPEN_WATER_ADAPTIVE_NEIGHBORS)
        } else {
            baseNeighborLimit
        }
        val neighborCount = queryVisibleNeighbors(
            host, unit, ownSlot, soa, terrain, spatialLayer, queryRadius, protectedClusterKey, scratch, effectiveNeighborLimit,
        )

        if (neighborCount == 0 && opposingCount == 0) {
            return passthrough(unit, desiredTarget, baseSpeedTarget, maximumSpeed)
        }

        val ownPosX = if (ownSlot >= 0) soa.posX[ownSlot] else unit.position.x
        val ownPosY = if (ownSlot >= 0) soa.posY[ownSlot] else unit.position.y
        val ownPos = if (ownSlot >= 0) (soa.positions[ownSlot] ?: unit.position) else unit.position
        val selfAx: Double
        val selfAy: Double
        val selfHs: Double
        val selfCapR: Double
        if (ownSlot >= 0) {
            selfAx = soa.spineAx[ownSlot]
            selfAy = soa.spineAy[ownSlot]
            selfHs = soa.halfSpine[ownSlot]
            selfCapR = soa.capRadius[ownSlot]
        } else when (collision) {
            is MovementCollisionShape.Circle -> {
                selfAx = 1.0; selfAy = 0.0; selfHs = 0.0; selfCapR = collision.radius
            }
            is MovementCollisionShape.Rectangle -> {
                selfAx = CapsuleGeometry.spineAxisX(collision, unit.heading)
                selfAy = CapsuleGeometry.spineAxisY(collision, unit.heading)
                selfHs = collision.halfSegment
                selfCapR = collision.capRadius
            }
        }

        if (collision is MovementCollisionShape.Rectangle && protectedClusterKey == null && opposingCount == 0) {
            val chkRightX = -desiredDir.y
            val chkRightY = desiredDir.x
            var activePeer = false
            val neighborSlots = scratch.neighborSlots
            for (i in 0 until neighborCount) {
                val pSlot = neighborSlots[i]
                if (!soa.isAnchored(pSlot)) {
                    activePeer = true
                    break
                }
                val clr = UnifiedCapsuleKernel.signedClearance(
                    ownPosX - soa.posX[pSlot], ownPosY - soa.posY[pSlot],
                    selfAx, selfAy, selfHs, selfCapR,
                    soa.spineAx[pSlot], soa.spineAy[pSlot], soa.halfSpine[pSlot], soa.capRadius[pSlot],
                )
                val latAbs = abs((soa.posX[pSlot] - ownPosX) * chkRightX + (soa.posY[pSlot] - ownPosY) * chkRightY)
                if (clr <= 6.0 && latAbs > selfCapR + soa.capRadius[pSlot] * 0.5) {
                    activePeer = true
                    break
                }
            }
            if (!activePeer) {
                return passthrough(unit, desiredTarget, baseSpeedTarget, maximumSpeed)
            }
        }

        val ownVel = when {
            ownSlot < 0 -> frozenVelocitySoa(soa, ownSlot, unit, movement)
            soa.isSlidingMode(ownSlot) -> scratch.velocity.set(soa.flightVelX[ownSlot], soa.flightVelY[ownSlot])
            else -> {
                val rad = Math.toRadians(soa.heading[ownSlot])
                val speed = soa.speed[ownSlot]
                scratch.velocity.set(sin(rad) * speed, -cos(rad) * speed)
            }
        }
        val desiredSpeed = clamp(abs(baseSpeedTarget), 0.0, maximumSpeed)
        val basePrefVel = scratch.preferred.set(desiredX * desiredSpeed, desiredY * desiredSpeed)
        val rightVec = scratch.lateral.set(-desiredY, desiredX) // 90 deg CW (right-hand in ScreenPlane x-right, y-down)

        // Measure actual perpendicular passable span across our travel direction so 2-tile / 3-tile corridors
        // where hulls can pass side-by-side keep lateral Boids & 2D ORCA overtaking active even in outer lanes,
        // attenuating to 0.0 ONLY inside true single-lane 1-tile pinches.
        val localClearanceWorld = estimateTransverseClearanceWorldWithSides(terrain, ownPos, rightVec, scratch)
        val leftWallClear = scratch.ownLeftClear
        val rightWallClear = scratch.ownRightClear
        val selfHalfWidth = UnifiedCapsuleKernel.transverseHalfWidth(selfAx, selfAy, selfHs, selfCapR, rightVec.x, rightVec.y)
        val singleLaneWidth = max(min(terrain.tileWidth, terrain.tileHeight).toDouble() * 1.15, 3.2 * selfHalfWidth)
        val wideOpenWidth = max(singleLaneWidth + 16.0, 5.8 * selfHalfWidth)
        val corridorOpenness = clamp(
            (localClearanceWorld - singleLaneWidth) / max(1.0, wideOpenWidth - singleLaneWidth),
            0.0,
            1.0,
        )

        evaluateNeighborsIntoScratch(
            unit = unit,
            soa = soa,
            selfAx = selfAx,
            selfAy = selfAy,
            selfHs = selfHs,
            selfCapR = selfCapR,
            terrain = terrain,
            movement = movement,
            contactLayer = contactLayer,
            scale = scale,
            desiredTarget = desiredTarget,
            desiredDir = desiredDir,
            rightVec = rightVec,
            distToTarget = distToTarget,
            desiredSpeed = desiredSpeed,
            maximumSpeed = maximumSpeed,
            finalPoint = finalPoint,
            delta = delta,
            terminalDockingWeight = terminalDockingWeight,
            dockingFade = dockingFade,
            ignoredContactUnitId = ignoredContactUnitId,
            engagementArcCenter = engagementArcCenter,
            engagementArcRadius = engagementArcRadius,
            protectedClusterKey = protectedClusterKey,
            isAdmittedSingleLane = isAdmittedSingleLane,
            ownPos = ownPos,
            ownVel = ownVel,
            localClearanceWorld = localClearanceWorld,
            leftWallClear = leftWallClear,
            rightWallClear = rightWallClear,
            selfHalfWidth = selfHalfWidth,
            corridorOpenness = corridorOpenness,
            neighborCount = neighborCount,
            config = config,
            scratch = scratch,
        )

        // Apply opposing-flow right-hand lane shift from bounded opposing query when corridor allows two lanes.
        if (!isAdmittedSingleLane && opposingCount > 0 && localClearanceWorld >= selfHalfWidth * 3.6) {
            val oppShift = computeOpposingRightShift(
                ownPos = ownPos,
                desiredDir = desiredDir,
                rightVec = rightVec,
                hardRadius = scale.hardRadius,
                opposingLookahead = opposingLookahead,
                corridorOpenness = corridorOpenness,
                maximumSpeed = maximumSpeed,
                ignoredContactUnitId = ignoredContactUnitId,
                soa = soa,
                opposingSlots = scratch.opposingSlots,
                opposingCount = opposingCount,
            )
            if (oppShift > scratch.rightShift) scratch.rightShift = oppShift
        }

        return finalizeGroundLocomotion(
            unit = unit,
            terrain = terrain,
            scale = scale,
            desiredTarget = desiredTarget,
            baseSpeedTarget = baseSpeedTarget,
            desiredDir = desiredDir,
            rightVec = rightVec,
            distToTarget = distToTarget,
            desiredSpeed = desiredSpeed,
            basePrefVel = basePrefVel,
            maximumSpeed = maximumSpeed,
            finalPoint = finalPoint,
            delta = delta,
            terminalDockingWeight = terminalDockingWeight,
            ownPos = ownPos,
            corridorOpenness = corridorOpenness,
            neighborCount = neighborCount,
            scratch = scratch,
        )
    }


    internal data class LpResult(val velocity: Vec2, val used3dFallback: Boolean)


    internal fun estimateLocalClearanceWorld(terrain: PlanningTerrain, pos: Position): Double =
        estimateLocalClearanceWorldImpl(terrain, pos)

    internal fun solveLinearProgram(
        lines: List<HalfPlane>,
        numFixed: Int,
        maxSpeed: Double,
        prefVelocity: Vec2,
    ): LpResult = solveLinearProgramImpl(lines, numFixed, maxSpeed, prefVelocity)

    internal fun computeResponsibility(
        self: MutableUnit,
        selfRadius: Double,
        peer: FrozenSpatialUnit,
        peerUnit: MutableUnit?,
        peerAnchored: Boolean,
    ): Double = computeResponsibilityImpl(self, selfRadius, peer, peerUnit, peerAnchored)

    internal fun computeResponsibility(
        selfMassOpt: Double?,
        selfRadius: Double,
        selfMove: MovementProfile,
        peer: FrozenSpatialUnit,
        peerAnchored: Boolean,
    ): Double = computeResponsibilityImpl(selfMassOpt, selfRadius, selfMove, peer, peerAnchored)
}

/** Transient handoff from a unit's turn to its integration on the same worker. */
internal class TurnIntegration {
    var busy = false
    var requestedHeading = 0.0
    var boundedHeading = 0.0
    var legalHeading = 0.0
    var speedTarget = 0.0
    var requestedFraction = 0.0
    var forwardTurnEscape = false
    var sailClearOfBank = false
    var leverShifted = false
    var shape: MovementCollisionShape? = null
    val hull get() = shape as? MovementCollisionShape.Rectangle
    var circle: CircularTerrain? = null
    var map: MapDefinition? = null
    var hullTerrain: HullTerrainGrid? = null
    var center: Position? = null
    var rotationalDisplaced: List<UnitContact.Adjustment> = emptyList()
    val collisionMap get() = checkNotNull(map)
    val postTurnCenter get() = checkNotNull(center)

    fun release() {
        shape = null
        circle = null
        map = null
        hullTerrain = null
        center = null
        rotationalDisplaced = emptyList()
        busy = false
    }
}

private val turnPool = ThreadLocal.withInitial { TurnIntegration() }

internal inline fun withTurnIntegration(integrate: (TurnIntegration) -> Unit) {
    val pooled = turnPool.get()
    val turn = if (pooled.busy) TurnIntegration() else pooled
    turn.busy = true
    try {
        integrate(turn)
    } finally {
        turn.release()
    }
}

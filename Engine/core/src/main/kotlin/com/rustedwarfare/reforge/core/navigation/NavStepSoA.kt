package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.max

/**
 * Step-start Structure-of-Arrays (SoA) primitive snapshot owned per [WorldSpatialIndex] instance
 * (`ADR-024 §2.1` / `ENG-P027-003`).
 *
 * Every active non-building, non-attachment unit in the spatial index receives a compact dense slot
 * `navSlot in 0 until count` at `WorldSpatialIndex.beginStep`. All circles are encoded uniformly as
 * degenerate capsules (`halfSpine = 0.0`, `spineAx = 1.0`, `spineAy = 0.0`, `capRadius = radius`),
 * enabling branchless, zero-polymorphism distance queries across all ground/naval/hover/air layers.
 *
 * Pre-allocated primitive arrays grow geometrically and are never shared across [WorldSpatialIndex.fork],
 * eliminating per-step `FrozenSpatialUnit` writes, `Double?` boxing, and pointer chasing in 60Hz hot loops.
 */
internal class NavStepSoA(initialCapacity: Int = 64) {
    var capacity: Int = max(16, initialCapacity)
        private set
    var count: Int = 0
        internal set

    // Pose & velocity (indexed by navSlot)
    var posX: DoubleArray = DoubleArray(capacity)
    var posY: DoubleArray = DoubleArray(capacity)
    var heading: DoubleArray = DoubleArray(capacity)
    var speed: DoubleArray = DoubleArray(capacity)
    var flightVelX: DoubleArray = DoubleArray(capacity)
    var flightVelY: DoubleArray = DoubleArray(capacity)
    var velX: DoubleArray = DoubleArray(capacity)
    var velY: DoubleArray = DoubleArray(capacity)
    var velSpeed: DoubleArray = DoubleArray(capacity)
    var desiredVelX: DoubleArray = DoubleArray(capacity)
    var desiredVelY: DoubleArray = DoubleArray(capacity)

    // Unified degenerate-capsule geometry (Circle => halfSpine = 0.0, spineAx = 1.0, spineAy = 0.0, capRadius = radius)
    var spineAx: DoubleArray = DoubleArray(capacity)
    var spineAy: DoubleArray = DoubleArray(capacity)
    var halfSpine: DoubleArray = DoubleArray(capacity)
    var capRadius: DoubleArray = DoubleArray(capacity)
    var hardRadius: DoubleArray = DoubleArray(capacity)
    var bufferRadius: DoubleArray = DoubleArray(capacity)
    var hardCoreScale: DoubleArray = DoubleArray(capacity)
    var definitionRadius: DoubleArray = DoubleArray(capacity)
    var height: DoubleArray = DoubleArray(capacity)
    var flightTargetHeight: DoubleArray = DoubleArray(capacity)

    // Kinematics & mass (`mass <= 0.0` encodes immovable / null mass; zero `Double?` boxing)
    var mass: DoubleArray = DoubleArray(capacity)
    var invMass: DoubleArray = DoubleArray(capacity)
    var moveSpeed: DoubleArray = DoubleArray(capacity)
    var maxTurnSpeed: DoubleArray = DoubleArray(capacity)

    // Packed layer & boolean capabilities
    var layer: ByteArray = ByteArray(capacity)
    var flags: IntArray = IntArray(capacity)

    // Cold identity & reference side-arrays (only read on tie-break, fog check, cluster match, or cold adapter)
    var unitIds: Array<String?> = arrayOfNulls(capacity)
    var updateKeys: Array<String?> = arrayOfNulls(capacity)
    var ownerPlayerIds: Array<String?> = arrayOfNulls(capacity)
    var teamIds: Array<String?> = arrayOfNulls(capacity)
    var producerIds: Array<String?> = arrayOfNulls(capacity)
    var parkedClusterKeys: Array<Any?> = arrayOfNulls(capacity)
    var activeClusterKeys: Array<Any?> = arrayOfNulls(capacity)
    var collisionShapes: Array<MovementCollisionShape?> = arrayOfNulls(capacity)
    var positions: Array<Position?> = arrayOfNulls(capacity)

    fun ensureCapacity(required: Int) {
        if (required <= capacity) return
        var next = capacity
        while (next < required) next = next shl 1
        capacity = next
        posX = posX.copyOf(next)
        posY = posY.copyOf(next)
        heading = heading.copyOf(next)
        speed = speed.copyOf(next)
        flightVelX = flightVelX.copyOf(next)
        flightVelY = flightVelY.copyOf(next)
        velX = velX.copyOf(next)
        velY = velY.copyOf(next)
        velSpeed = velSpeed.copyOf(next)
        desiredVelX = desiredVelX.copyOf(next)
        desiredVelY = desiredVelY.copyOf(next)
        spineAx = spineAx.copyOf(next)
        spineAy = spineAy.copyOf(next)
        halfSpine = halfSpine.copyOf(next)
        capRadius = capRadius.copyOf(next)
        hardRadius = hardRadius.copyOf(next)
        bufferRadius = bufferRadius.copyOf(next)
        hardCoreScale = hardCoreScale.copyOf(next)
        definitionRadius = definitionRadius.copyOf(next)
        height = height.copyOf(next)
        flightTargetHeight = flightTargetHeight.copyOf(next)
        mass = mass.copyOf(next)
        invMass = invMass.copyOf(next)
        moveSpeed = moveSpeed.copyOf(next)
        maxTurnSpeed = maxTurnSpeed.copyOf(next)
        layer = layer.copyOf(next)
        flags = flags.copyOf(next)
        unitIds = unitIds.copyOf(next)
        updateKeys = updateKeys.copyOf(next)
        ownerPlayerIds = ownerPlayerIds.copyOf(next)
        teamIds = teamIds.copyOf(next)
        producerIds = producerIds.copyOf(next)
        parkedClusterKeys = parkedClusterKeys.copyOf(next)
        activeClusterKeys = activeClusterKeys.copyOf(next)
        collisionShapes = collisionShapes.copyOf(next)
        positions = positions.copyOf(next)
    }

    fun clearTrailingRefs(fromSlot: Int, toSlotExclusive: Int) {
        for (i in fromSlot until toSlotExclusive) {
            unitIds[i] = null
            updateKeys[i] = null
            ownerPlayerIds[i] = null
            teamIds[i] = null
            producerIds[i] = null
            parkedClusterKeys[i] = null
            activeClusterKeys[i] = null
            collisionShapes[i] = null
            positions[i] = null
        }
    }

    fun writeGeometry(slot: Int, shape: MovementCollisionShape, headingDeg: Double) {
        when (shape) {
            is MovementCollisionShape.Circle -> {
                spineAx[slot] = 1.0
                spineAy[slot] = 0.0
                halfSpine[slot] = 0.0
                capRadius[slot] = shape.radius
            }
            is MovementCollisionShape.Rectangle -> {
                spineAx[slot] = CapsuleGeometry.spineAxisX(shape, headingDeg)
                spineAy[slot] = CapsuleGeometry.spineAxisY(shape, headingDeg)
                halfSpine[slot] = shape.halfSegment
                capRadius[slot] = shape.capRadius
            }
        }
    }

    fun writeMass(slot: Int, rawMass: Double?) {
        if (rawMass != null && rawMass.isFinite() && rawMass > 0.0) {
            mass[slot] = rawMass
            invMass[slot] = 1.0 / rawMass
        } else {
            mass[slot] = 0.0
            invMass[slot] = 0.0
        }
    }

    fun isMoving(slot: Int): Boolean = (flags[slot] and FLAG_MOVING) != 0
    fun isAnchored(slot: Int): Boolean = (flags[slot] and FLAG_ANCHORED) != 0
    fun isDisplaceable(slot: Int): Boolean = (flags[slot] and FLAG_DISPLACEABLE) != 0
    fun hasMoveOrder(slot: Int): Boolean = (flags[slot] and FLAG_HAS_MOVE_ORDER) != 0
    fun isSlidingMode(slot: Int): Boolean = (flags[slot] and FLAG_SLIDING_MODE) != 0
    fun hasAttachments(slot: Int): Boolean = (flags[slot] and FLAG_HAS_ATTACHMENTS) != 0
    fun isFactoryExitPhasing(slot: Int): Boolean = (flags[slot] and FLAG_FACTORY_EXIT_PHASING) != 0
    fun isNativeTransportPlacement(slot: Int): Boolean = (flags[slot] and FLAG_NATIVE_TRANSPORT) != 0
    fun isCapsule(slot: Int): Boolean = (flags[slot] and FLAG_IS_CAPSULE) != 0
    fun isStrictExteriorWall(slot: Int): Boolean = (flags[slot] and FLAG_STRICT_EXTERIOR_WALL) != 0
    fun isCircleHardCore(slot: Int): Boolean = (flags[slot] and FLAG_CIRCLE_HARD_CORE) != 0
    fun isAltEscortActive(slot: Int): Boolean = (flags[slot] and FLAG_ALT_ESCORT) != 0
    fun canTurnInPlace(slot: Int): Boolean = (flags[slot] and FLAG_CAN_TURN_IN_PLACE) != 0
    fun isPhasingCenterInBuilding(slot: Int): Boolean = (flags[slot] and FLAG_PHASING_CENTER_IN_BUILDING) != 0
    fun isPhasingFriendlyClearance(slot: Int): Boolean = (flags[slot] and FLAG_PHASING_FRIENDLY_CLEARANCE) != 0

    fun coreHalfSpine(slot: Int, pairStrict: Boolean): Double =
        if (pairStrict) halfSpine[slot] else if (isCircleHardCore(slot)) 0.0 else halfSpine[slot] * hardCoreScale[slot]

    fun coreCapRadius(slot: Int, pairStrict: Boolean): Double =
        if (pairStrict) capRadius[slot] else capRadius[slot] * hardCoreScale[slot]

    /** Cold/test adapter populating or creating a [FrozenSpatialUnit] from SoA slot [slot]. */
    fun populateFrozenUnit(slot: Int, target: FrozenSpatialUnit?): FrozenSpatialUnit {
        val pos = positions[slot] ?: Position(posX[slot], posY[slot])
        val fv = Position(flightVelX[slot], flightVelY[slot])
        val rawMass = mass[slot]
        val boxedMass: Double? = if (rawMass > 0.0) rawMass else null
        val shape = collisionShapes[slot] ?: MovementCollisionShape.Circle(hardRadius[slot])
        val layerEnum = SpatialLayer.entries[layer[slot].toInt()]
        val f = flags[slot]
        if (target != null) {
            target.unitId = checkNotNull(unitIds[slot])
            target.updateKey = checkNotNull(updateKeys[slot])
            target.ownerPlayerId = checkNotNull(ownerPlayerIds[slot])
            target.layer = layerEnum
            target.position = pos
            target.heading = heading[slot]
            target.speed = speed[slot]
            target.flightVelocity = fv
            target.hardRadius = hardRadius[slot]
            target.bufferRadius = bufferRadius[slot]
            target.nativeTransportPlacement = (f and FLAG_NATIVE_TRANSPORT) != 0
            target.moving = (f and FLAG_MOVING) != 0
            target.anchored = (f and FLAG_ANCHORED) != 0
            target.displaceableInContact = (f and FLAG_DISPLACEABLE) != 0
            target.hasMoveOrder = (f and FLAG_HAS_MOVE_ORDER) != 0
            target.collisionShape = shape
            target.mass = boxedMass
            target.moveSpeed = moveSpeed[slot]
            target.maxTurnSpeed = maxTurnSpeed[slot]
            target.slidingMode = (f and FLAG_SLIDING_MODE) != 0
            target.hasAttachments = (f and FLAG_HAS_ATTACHMENTS) != 0
            target.definitionRadius = definitionRadius[slot]
            target.height = height[slot]
            target.flightTargetHeight = flightTargetHeight[slot]
            target.parkedClusterKey = parkedClusterKeys[slot]
            target.activeClusterKey = activeClusterKeys[slot]
            target.velX = velX[slot]
            target.velY = velY[slot]
            target.velSpeed = velSpeed[slot]
            target.factoryExitPhasing = (f and FLAG_FACTORY_EXIT_PHASING) != 0
            target.posX = posX[slot]
            target.posY = posY[slot]
            return target
        }
        return FrozenSpatialUnit(
            unitId = checkNotNull(unitIds[slot]),
            updateKey = checkNotNull(updateKeys[slot]),
            ownerPlayerId = checkNotNull(ownerPlayerIds[slot]),
            layer = layerEnum,
            position = pos,
            heading = heading[slot],
            speed = speed[slot],
            flightVelocity = fv,
            hardRadius = hardRadius[slot],
            bufferRadius = bufferRadius[slot],
            nativeTransportPlacement = (f and FLAG_NATIVE_TRANSPORT) != 0,
            moving = (f and FLAG_MOVING) != 0,
            anchored = (f and FLAG_ANCHORED) != 0,
            displaceableInContact = (f and FLAG_DISPLACEABLE) != 0,
            hasMoveOrder = (f and FLAG_HAS_MOVE_ORDER) != 0,
            collisionShape = shape,
            mass = boxedMass,
            moveSpeed = moveSpeed[slot],
            maxTurnSpeed = maxTurnSpeed[slot],
            slidingMode = (f and FLAG_SLIDING_MODE) != 0,
            hasAttachments = (f and FLAG_HAS_ATTACHMENTS) != 0,
            definitionRadius = definitionRadius[slot],
            height = height[slot],
            flightTargetHeight = flightTargetHeight[slot],
            parkedClusterKey = parkedClusterKeys[slot],
            activeClusterKey = activeClusterKeys[slot],
            velX = velX[slot],
            velY = velY[slot],
            velSpeed = velSpeed[slot],
            factoryExitPhasing = (f and FLAG_FACTORY_EXIT_PHASING) != 0,
            posX = posX[slot],
            posY = posY[slot],
        )
    }

    companion object {
        const val FLAG_MOVING: Int = 1 shl 0
        const val FLAG_ANCHORED: Int = 1 shl 1
        const val FLAG_DISPLACEABLE: Int = 1 shl 2
        const val FLAG_HAS_MOVE_ORDER: Int = 1 shl 3
        const val FLAG_SLIDING_MODE: Int = 1 shl 4
        const val FLAG_HAS_ATTACHMENTS: Int = 1 shl 5
        const val FLAG_FACTORY_EXIT_PHASING: Int = 1 shl 6
        const val FLAG_NATIVE_TRANSPORT: Int = 1 shl 7
        const val FLAG_IS_CAPSULE: Int = 1 shl 8
        const val FLAG_STRICT_EXTERIOR_WALL: Int = 1 shl 9
        const val FLAG_CIRCLE_HARD_CORE: Int = 1 shl 10
        const val FLAG_ALT_ESCORT: Int = 1 shl 11
        const val FLAG_CAN_TURN_IN_PLACE: Int = 1 shl 12
        const val FLAG_PHASING_CENTER_IN_BUILDING: Int = 1 shl 13
        const val FLAG_PHASING_FRIENDLY_CLEARANCE: Int = 1 shl 14

        @Suppress("LongParameterList")
        fun packFlags(
            moving: Boolean,
            anchored: Boolean,
            displaceable: Boolean,
            hasMoveOrder: Boolean,
            slidingMode: Boolean,
            hasAttachments: Boolean,
            factoryExitPhasing: Boolean,
            nativeTransportPlacement: Boolean,
            isCapsule: Boolean,
            strictExteriorWall: Boolean = false,
            circleHardCore: Boolean = false,
            altEscortActive: Boolean = false,
            canTurnInPlace: Boolean = true,
            phasingCenterInBuilding: Boolean = false,
            phasingFriendlyClearance: Boolean = false,
        ): Int {
            var bits = 0
            if (moving) bits = bits or FLAG_MOVING
            if (anchored) bits = bits or FLAG_ANCHORED
            if (displaceable) bits = bits or FLAG_DISPLACEABLE
            if (hasMoveOrder) bits = bits or FLAG_HAS_MOVE_ORDER
            if (slidingMode) bits = bits or FLAG_SLIDING_MODE
            if (hasAttachments) bits = bits or FLAG_HAS_ATTACHMENTS
            if (factoryExitPhasing) bits = bits or FLAG_FACTORY_EXIT_PHASING
            if (nativeTransportPlacement) bits = bits or FLAG_NATIVE_TRANSPORT
            if (isCapsule) bits = bits or FLAG_IS_CAPSULE
            if (strictExteriorWall) bits = bits or FLAG_STRICT_EXTERIOR_WALL
            if (circleHardCore) bits = bits or FLAG_CIRCLE_HARD_CORE
            if (altEscortActive) bits = bits or FLAG_ALT_ESCORT
            if (canTurnInPlace) bits = bits or FLAG_CAN_TURN_IN_PLACE
            if (phasingCenterInBuilding) bits = bits or FLAG_PHASING_CENTER_IN_BUILDING
            if (phasingFriendlyClearance) bits = bits or FLAG_PHASING_FRIENDLY_CLEARANCE
            return bits
        }
    }
}

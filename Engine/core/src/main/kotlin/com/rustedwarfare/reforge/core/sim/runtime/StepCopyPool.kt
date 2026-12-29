package com.rustedwarfare.reforge.core.sim.runtime

/** Private to one state, never exported through observations or data-class copies. */
internal class StepCopyPool {
    private val cells = ArrayList<UnitBuffer>()
    private val unbound = ArrayList<UnitBuffer>()
    private val shots = ArrayList<MutableProjectile>()
    private val discoveries = ArrayList<LinkedHashMap<Pair<Int, Int>, Long>>()
    private var usedUnbound = 0

    private var boundEnd = 0
    private var shotEnd = 0
    private var discoveryEnd = 0

    // The previous copy is no longer published. Drop its unused suffix, keeping
    // the backing arrays and the hot prefix, including stable sparse slot IDs.
    fun begin() {
        cells.retireAfter(boundEnd)
        unbound.retireAfter(usedUnbound)
        shots.retireAfter(shotEnd)
        discoveries.retireAfter(discoveryEnd)
        boundEnd = 0
        usedUnbound = 0
        shotEnd = 0
        discoveryEnd = 0
    }

    fun unit(source: MutableUnit, epoch: Long): MutableUnit {
        val bound = source.slotIndex >= 0
        val buffers = if (bound) cells else unbound
        val i = if (bound) source.slotIndex else usedUnbound++
        if (bound && i >= boundEnd) boundEnd = i + 1
        if (i >= buffers.size) {
            buffers.ensureCapacity(i + 1)
            while (buffers.size <= i) buffers.add(UnitBuffer(source))
        }
        return buffers[i].overwrite(source, epoch)
    }

    fun projectile(i: Int, source: MutableProjectile, slots: UnitSlots, inFlight: Boolean): MutableProjectile {
        shotEnd = i + 1
        if (i == shots.size) { shots.add(source.copy(expansion = null)) }
        return shots[i].also { it.copyFrom(source, slots, inFlight) }
    }

    fun discovery(i: Int, cells: Map<Pair<Int, Int>, Long>): MutableMap<Pair<Int, Int>, Long> {
        discoveryEnd = i + 1
        if (i == discoveries.size) discoveries.add(LinkedHashMap())
        // A map-sized opening reveal can leave tens of thousands of empty buckets.
        // LinkedHashMap.clear scans every bucket even for a one-tile delta.
        val previous = discoveries[i].size
        if (previous >= 1024 && cells.size < previous / 8) discoveries[i] = LinkedHashMap()
        return discoveries[i].also { it.syncOrdered(cells) }
    }

    // Conversions may replace a weapon array or change which slot aliases the main gun.
    // Keep independent backing guns even when the current loadout does not expose them.
    private class UnitBuffer(seed: MutableUnit) {
        private val shell = seed.copy(combat = null, namedWeaponSlots = null, flightRuntime = null, builderRuntime = null)
        private val main = MutableCombat(0.0)
        private val secondary = ArrayList<MutableCombat>()
        private var named: Array<MutableCombat>? = null

        fun overwrite(source: MutableUnit, epoch: Long): MutableUnit {
            shell.copyFrom(source, epoch)
            shell.combat = source.combat?.let { main.copyFrom(it) }
            shell.namedWeaponSlots = source.namedWeaponSlots?.let { weapons ->
                while (secondary.size < weapons.size) secondary.add(MutableCombat(0.0))
                val dst = named?.takeIf { it.size == weapons.size } ?: Array(weapons.size) { main }.also { named = it }
                for (i in weapons.indices) {
                    val gun = weapons[i]
                    dst[i] = if (gun === source.combat) main else secondary[i].copyFrom(gun)
                }
                dst
            }
            return shell
        }
    }
}

private fun MutableCombat.copyFrom(source: MutableCombat): MutableCombat {
    turretHeading = source.turretHeading
    angularVelocity = source.angularVelocity
    cooldown = source.cooldown
    targetId = source.targetId
    offset = source.offset
    randomCounter = source.randomCounter
    idleBaseHeading = source.idleBaseHeading
    idleTimer = source.idleTimer
    idleOffset = source.idleOffset
    idleDirection = source.idleDirection
    idleReached = source.idleReached
    idleHold = source.idleHold
    oddShot = source.oddShot
    patrolSearchTimer = source.patrolSearchTimer
    patrolDispatchTimer = source.patrolDispatchTimer
    warmup = source.warmup
    aimReady = source.aimReady
    rangeOverride = source.rangeOverride
    return this
}

private fun MutableProjectile.copyFrom(source: MutableProjectile, slots: UnitSlots, inFlight: Boolean) {
    objectId = source.objectId
    sourceUnitId = source.sourceUnitId
    targetUnitId = source.targetUnitId
    position = source.position
    heading = source.heading
    remainingLife = source.remainingLife
    offset = source.offset
    scatter = source.scatter
    speed = source.speed
    damage = source.damage
    height = source.height
    age = source.age
    deflectionHealth = source.deflectionHealth
    intercepted = source.intercepted
    instant = source.instant
    nonDeflectable = source.nonDeflectable
    ground = source.ground
    verticalSpeed = source.verticalSpeed
    groundDistanceSquared = source.groundDistanceSquared
    missile = source.missile
    missileReachedApex = source.missileReachedApex
    missileRawAz = source.missileRawAz
    sourceWeaponName = source.sourceWeaponName
    nuclearTarget = source.nuclearTarget
    acceleration = source.acceleration
    splash = source.splash
    retargetOnDeath = source.retargetOnDeath
    ballistic = source.ballistic
    ballisticReachedApex = source.ballisticReachedApex
    ballisticRawAz = source.ballisticRawAz
    appearance = source.appearance
    lightning = source.lightning
    hitApplied = source.hitApplied
    lightningSegment = source.lightningSegment
    damageModifiers = source.damageModifiers
    beam = source.beam
    beamSegment = source.beamSegment
    startDelay = source.startDelay
    areaHits = source.areaHits
    alwaysVisibleInFog = source.alwaysVisibleInFog
    revealFogPending = source.revealFogPending
    nukeTagged = source.nukeTagged
    interception = source.interception
    scoutPayload = source.scoutPayload
    sourceOwnerId = source.sourceOwnerId
    attachmentRetargetMount = source.attachmentRetargetMount
    steering = source.steering
    endOfLife = source.endOfLife
    derivedOnExpiry = source.derivedOnExpiry
    hitSound = source.hitSound
    laserEffect = source.laserEffect
    instantReuseLast = source.instantReuseLast
    alive = source.alive
    targetCell = source.targetCell
    targetGeneration = source.targetGeneration
    expansion = source.expansion?.let { slots.copyExpansion(it) }
    countedAsInFlightNuke = inFlight
    worldId = source.worldId
}

internal fun <T> Collection<T>.sameOrder(other: Collection<T>): Boolean {
    if (size != other.size) return false
    if (isEmpty()) return true
    val cursor = other.iterator()
    for (item in this) if (item != cursor.next()) return false
    return true
}

internal fun <T> MutableSet<T>.syncOrdered(source: Set<T>) {
    if (sameOrder(source)) return
    clear()
    if (source.isNotEmpty()) addAll(source)
}

internal fun <K, V> MutableMap<K, V>.syncOrdered(source: Map<K, V>) {
    if (source.isEmpty() && isEmpty()) return
    if (!keys.sameOrder(source.keys)) clear()
    if (source.isNotEmpty()) putAll(source)
}

internal fun <K, V> MutableMap<K, V>.syncLookup(source: Map<K, V>) {
    if (source.isEmpty()) {
        if (isNotEmpty()) clear()
        return
    }
    if (size != source.size) clear()
    putAll(source)
    // Equal cardinality can mask key turnover. Rebuild only on that cold path.
    if (size != source.size) {
        clear()
        putAll(source)
    }
}

internal fun <T> MutableList<T>.overwriteFrom(source: List<T>) {
    clear()
    for (i in source.indices) add(source[i])
}

internal fun BuilderRuntime.overwriteFrom(source: BuilderRuntime, epoch: Long): BuilderRuntime {
    constructionProgress = source.constructionProgress
    constructionElapsed = source.constructionElapsed
    constructionRetryTime = source.constructionRetryTime
    constructionPreparation = source.constructionPreparation
    constructionWorking = source.constructionWorking
    nanoHeading = source.nanoHeading
    previousWorkTargetActive = source.previousWorkTargetActive
    repairScanElapsed = source.repairScanElapsed
    reclaimed = source.reclaimed
    incomeElapsed = source.incomeElapsed
    productionSide = source.productionSide
    factoryRally = source.factoryRally
    autoRecruitCooldownUntilStep = source.autoRecruitCooldownUntilStep
    autoRebalanceCooldownUntilStep = source.autoRebalanceCooldownUntilStep
    touchdownYieldWaitStartStep = source.touchdownYieldWaitStartStep
    touchdownYieldWaitBlueprintId = source.touchdownYieldWaitBlueprintId
    autoUpgradeChain = source.autoUpgradeChain
    ownerEpoch = epoch
    return this
}

internal fun FlightRuntime.overwriteFrom(source: FlightRuntime, epoch: Long): FlightRuntime {
    heightPhase = source.heightPhase
    flightIdleTime = source.flightIdleTime
    bomberApproach = source.bomberApproach
    flightVelocity = source.flightVelocity
    rotorPhase = source.rotorPhase
    rotorHeightOffset = source.rotorHeightOffset
    flightLanded = source.flightLanded
    flightLandedInWater = source.flightLandedInWater
    sinkSpeed = source.sinkSpeed
    waterSettled = source.waterSettled
    ownerEpoch = epoch
    return this
}

internal fun <T> ArrayList<T>.retireAfter(used: Int) {
    while (size > used) removeAt(lastIndex)
}

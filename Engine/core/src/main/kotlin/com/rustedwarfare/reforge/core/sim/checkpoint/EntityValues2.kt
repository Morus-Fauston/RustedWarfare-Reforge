package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

internal fun StateWriter.writeMoveArrival(value: MoveArrival) {
    writePosition(value.originalTarget)
    writePosition(value.stoppedAt)
    stream.double(value.distance)
    stream.long(value.stepIndex)
    stream.boolean(value.group)
}

internal fun StateReader.readMoveArrival(): MoveArrival = MoveArrival(
    originalTarget = readPosition(),
    stoppedAt = readPosition(),
    distance = stream.double(),
    stepIndex = stream.long(),
    group = stream.boolean(),
)

internal fun StateWriter.writeRouteContinuation(value: RouteContinuation) {
    writePosition(value.anchor)
    writePosition(value.successor)
    stream.boolean(value.ready)
    stream.boolean(value.waiting)
}

internal fun StateReader.readRouteContinuation(): RouteContinuation = RouteContinuation(
    anchor = readPosition(),
    successor = readPosition(),
    ready = stream.boolean(),
    waiting = stream.boolean(),
)

internal fun StateWriter.writeLandingMember(value: LandingMember) {
    group(value.group)
    optional(value.claimed) { item -> writePosition(item) }
    stream.double(value.claimedHeading)
    stream.boolean(value.parked)
    stream.int(value.flankSign)
    stream.long(value.lowProgressTicks)
    stream.double(value.bestDistToGoal)
}

internal fun StateReader.readLandingMember(): LandingMember = LandingMember(
    group = group(),
    claimed = optional { readPosition() },
    claimedHeading = stream.double(),
    parked = stream.boolean(),
    flankSign = stream.int(),
    lowProgressTicks = stream.long(),
    bestDistToGoal = stream.double(),
)

internal fun StateWriter.writeReactiveKTurnState(value: ReactiveKTurnState) {
    writePosition(value.trapOrigin)
    stream.int(value.gearReversalsUsed)
    stream.boolean(value.reversingPhase)
    writePosition(value.phaseStartPos)
    stream.double(value.phaseStartHeading)
    stream.double(value.reverseDistanceGoal)
    stream.double(value.turnSign)
    stream.int(value.phaseTicks)
    stream.int(value.stalledTicks)
    stream.long(value.cooldownUntilStep)
    stream.boolean(value.terrainBlockedInPhase)
    stream.int(value.dynamicRefundsRemaining)
}

internal fun StateReader.readReactiveKTurnState(): ReactiveKTurnState = ReactiveKTurnState(
    trapOrigin = readPosition(),
    gearReversalsUsed = stream.int(),
    reversingPhase = stream.boolean(),
    phaseStartPos = readPosition(),
    phaseStartHeading = stream.double(),
    reverseDistanceGoal = stream.double(),
    turnSign = stream.double(),
    phaseTicks = stream.int(),
    stalledTicks = stream.int(),
    cooldownUntilStep = stream.long(),
    terrainBlockedInPhase = stream.boolean(),
    dynamicRefundsRemaining = stream.int(),
)

internal fun StateWriter.writeNavigationRequestAudit(value: NavigationRequestAudit) {
    stream.int(value.singleNodePathCount.toInt())
    optional(value.logicalRequestX) { item -> stream.float(item) }
    optional(value.logicalRequestY) { item -> stream.float(item) }
    stream.list(value.pendingPathNodeCounts) { item -> stream.int(item) }
    stream.list(value.consumedPathNodeCounts) { item -> stream.int(item) }
    stream.int(value.qBeforeDispatch.toInt())
}

internal fun StateReader.readNavigationRequestAudit(): NavigationRequestAudit = NavigationRequestAudit(
    singleNodePathCount = stream.int().toByte(),
    logicalRequestX = optional { stream.float() },
    logicalRequestY = optional { stream.float() },
    pendingPathNodeCounts = stream.list { stream.int() },
    consumedPathNodeCounts = stream.list { stream.int() },
    qBeforeDispatch = stream.int().toByte(),
)

internal fun StateWriter.writeAmphibiousJetState(value: AmphibiousJetState) {
    stream.float(value.phase)
    stream.float(value.verticalSpeed)
    stream.boolean(value.flyingIntent)
    stream.float(value.wingFold)
    stream.boolean(value.surfacePresentation)
    stream.boolean(value.landed)
    stream.boolean(value.landedInWater)
    stream.boolean(value.terrainPausedMove)
}

internal fun StateReader.readAmphibiousJetState(): AmphibiousJetState = AmphibiousJetState(
    phase = stream.float(),
    verticalSpeed = stream.float(),
    flyingIntent = stream.boolean(),
    wingFold = stream.float(),
    surfacePresentation = stream.boolean(),
    landed = stream.boolean(),
    landedInWater = stream.boolean(),
    terrainPausedMove = stream.boolean(),
)

internal fun StateWriter.writeBomberApproach(value: BomberApproach) {
    stream.float(value.angle)
    stream.boolean(value.breakingAway)
}

internal fun StateReader.readBomberApproach(): BomberApproach = BomberApproach(
    angle = stream.float(),
    breakingAway = stream.boolean(),
)

internal fun StateWriter.writeAttachmentBinding(value: AttachmentBinding) {
    stream.string(value.parentId)
    writeAttachmentSlotDefinition(value.slot)
    stream.double(value.parentHeading)
    optional(value.keptOwner) { stream.string(it) }
    stream.boolean(value.cargo)
    stream.double(value.heightOffset)
    stream.double(value.directionOffset)
    stream.boolean(value.explicitOwner)
}

internal fun StateReader.readAttachmentBinding(): AttachmentBinding = AttachmentBinding(
    parentId = stream.string(),
    slot = readAttachmentSlotDefinition(),
    parentHeading = stream.double().also { require(it.isFinite()) },
    keptOwner = optional { stream.string() },
    cargo = stream.boolean(),
    heightOffset = stream.double().also { require(it.isFinite()) },
    directionOffset = stream.double().also { require(it.isFinite()) },
    explicitOwner = stream.boolean(),
)

internal fun StateWriter.writeAttachmentOrder(value: AttachmentOrder) {
    when (value) {
        is AttachmentOrder.Install -> { stream.int(0); writeInstall(value) }
        is AttachmentOrder.Upgrade -> { stream.int(1); writeUpgrade(value) }
        is AttachmentOrder.Reclaim -> { stream.int(2); writeReclaim(value) }
        is AttachmentOrder.Cancel -> { stream.int(3); writeCancel(value) }
    }
}

internal fun StateReader.readAttachmentOrder(): AttachmentOrder = when (stream.int()) {
    0 -> readInstall()
    1 -> readUpgrade()
    2 -> readReclaim()
    3 -> readCancel()
    else -> error("Invalid AttachmentOrder tag")
}

internal fun StateWriter.writeAttachmentInterceptorState(value: AttachmentInterceptorState) {
    stream.int(value.ammo)
    stream.boolean(value.offline)
    stream.list(value.rounds) { item -> stream.float(item) }
    stream.boolean(value.switchPending)
    stream.int(value.roundsAheadOfReclaim)
}

internal fun StateReader.readAttachmentInterceptorState(): AttachmentInterceptorState = AttachmentInterceptorState(
    ammo = stream.int(),
    offline = stream.boolean(),
    rounds = stream.list { stream.float() },
    switchPending = stream.boolean(),
    roundsAheadOfReclaim = stream.int(),
)

internal fun StateWriter.writeSpiderBlink(value: SpiderBlink) {
    writePosition(value.target)
    stream.long(value.queuedAt)
    stream.int(value.duration)
    stream.int(value.remaining)
}

internal fun StateReader.readSpiderBlink(): SpiderBlink = SpiderBlink(
    target = readPosition(),
    queuedAt = stream.long(),
    duration = stream.int(),
    remaining = stream.int(),
)

internal fun StateWriter.writeProducedOrigin(value: ProducedOrigin) {
    stream.string(value.producerId)
    stream.string(value.factoryTypeId)
    stream.string(value.unitTypeId)
    optional(value.exitProfile) { item -> stream.int(item.ordinal) }
}

internal fun StateReader.readProducedOrigin(): ProducedOrigin = ProducedOrigin(
    producerId = stream.string(),
    factoryTypeId = stream.string(),
    unitTypeId = stream.string(),
    exitProfile = optional { stream.ordinal(FactoryExitProfile.entries) },
)

internal fun StateWriter.writeScoutOrigin(value: ScoutOrigin) {
    stream.string(value.sourceUnitId)
    stream.long(value.projectileId)
}

internal fun StateReader.readScoutOrigin(): ScoutOrigin = ScoutOrigin(
    sourceUnitId = stream.string(),
    projectileId = stream.long(),
)

internal fun StateWriter.writeTransportState(value: TransportState) {
    stream.list(value.passengerIds) { item -> stream.string(item) }
    stream.boolean(value.unloading)
    stream.float(value.unloadRemaining)
    stream.boolean(value.motionGate)
    stream.boolean(value.liquid)
    stream.boolean(value.airCorpseLanded)
}

internal fun StateReader.readTransportState(): TransportState = TransportState(
    passengerIds = stream.list { stream.string() },
    unloading = stream.boolean(),
    unloadRemaining = stream.float(),
    motionGate = stream.boolean(),
    liquid = stream.boolean(),
    airCorpseLanded = stream.boolean(),
)

internal fun StateWriter.writeTransportExitObservation(value: TransportExitObservation) {
    stream.string(value.previousCarrierId)
    stream.float(value.remaining)
}

internal fun StateReader.readTransportExitObservation(): TransportExitObservation = TransportExitObservation(
    previousCarrierId = stream.string(),
    remaining = stream.float(),
)

internal fun StateWriter.writeCustomActionState(value: CustomActionState) {
    stream.list(value.queue) { item -> writePendingUnitAction(item) }
    stream.map(value.cooldownEnds) { key, item -> stream.string(key); stream.int(item) }
    stream.float(value.automaticCooldown)
}

internal fun StateReader.readCustomActionState(): CustomActionState = CustomActionState(
    queue = stream.list { readPendingUnitAction() },
    cooldownEnds = stream.map { stream.string() to stream.int() },
    automaticCooldown = stream.float(),
)

internal fun StateWriter.writeOrdnanceState(value: OrdnanceState) {
    stream.int(value.ammo)
    stream.list(value.queue) { item -> writePendingOrdnance(item) }
    optional(value.turretHeading) { item -> stream.double(item) }
    stream.float(value.doors)
    stream.boolean(value.doorTargetOpen)
    stream.float(value.doorBlendBase)
    stream.float(value.doorBlendWeight)
    optional(value.interceptorFireAge) { item -> stream.float(item) }
}

internal fun StateReader.readOrdnanceState(): OrdnanceState = OrdnanceState(
    ammo = stream.int(),
    queue = stream.list { readPendingOrdnance() },
    turretHeading = optional { stream.double() },
    doors = stream.float(),
    doorTargetOpen = stream.boolean(),
    doorBlendBase = stream.float(),
    doorBlendWeight = stream.float(),
    interceptorFireAge = optional { stream.float() },
)

internal fun StateWriter.writeMutablePointDefense(value: MutablePointDefense) {
    stream.float(value.energy)
    stream.boolean(value.exhausted)
}

internal fun StateReader.readMutablePointDefense(): MutablePointDefense = MutablePointDefense(
    energy = stream.float(),
    exhausted = stream.boolean(),
)

internal fun StateWriter.writeMechState(value: MechState) {
    stream.double(value.bodyAngle)
    stream.double(value.motionAngle)
    stream.double(value.angularVelocity)
    stream.boolean(value.reversing)
    stream.boolean(value.hadMotionAim)
    stream.double(value.hold)
    stream.double(value.sweepTime)
    stream.double(value.sweepOffset)
    stream.boolean(value.sweepReached)
    stream.long(value.sweepCycle)
    stream.list(value.feet) { item -> writeMechFootState(item) }
    optional(value.gaitPosition) { item -> writePosition(item) }
    stream.double(value.gaitHeading)
}

internal fun StateReader.readMechState(): MechState = MechState(
    bodyAngle = stream.double(),
    motionAngle = stream.double(),
    angularVelocity = stream.double(),
    reversing = stream.boolean(),
    hadMotionAim = stream.boolean(),
    hold = stream.double(),
    sweepTime = stream.double(),
    sweepOffset = stream.double(),
    sweepReached = stream.boolean(),
    sweepCycle = stream.long(),
    feet = stream.list { readMechFootState() },
    gaitPosition = optional { readPosition() },
    gaitHeading = stream.double(),
)

internal fun StateWriter.writeGroundProjectileProfile(value: GroundProjectileProfile) {
    stream.float(value.areaDamage)
    stream.float(value.areaRadius)
    stream.float(value.spread)
    stream.float(value.initialVerticalSpeed)
    stream.float(value.gravity)
    stream.float(value.trueGravity)
    stream.float(value.speedSpread)
    stream.boolean(value.resolveAtSnapshot)
}

internal fun StateReader.readGroundProjectileProfile(): GroundProjectileProfile = GroundProjectileProfile(
    areaDamage = stream.float(),
    areaRadius = stream.float(),
    spread = stream.float(),
    initialVerticalSpeed = stream.float(),
    gravity = stream.float(),
    trueGravity = stream.float(),
    speedSpread = stream.float(),
    resolveAtSnapshot = stream.boolean(),
)

internal fun StateWriter.writeDeathExplosionProfile(value: DeathExplosionProfile) {
    stream.float(value.damage)
    stream.float(value.radius)
    stream.float(value.expandTime)
    stream.boolean(value.nuclear)
    stream.boolean(value.authored)
}

internal fun StateReader.readDeathExplosionProfile(): DeathExplosionProfile = DeathExplosionProfile(
    damage = stream.float(),
    radius = stream.float(),
    expandTime = stream.float(),
    nuclear = stream.boolean(),
    authored = stream.boolean(),
)

internal fun StateWriter.writeSoundPitchRange(value: SoundPitchRange) {
    stream.float(value.min)
    stream.float(value.max)
}

internal fun StateReader.readSoundPitchRange(): SoundPitchRange = SoundPitchRange(
    min = stream.float(),
    max = stream.float(),
)

internal fun StateWriter.writeMotionGoalGeometry(value: MotionGoalGeometry) {
    when (value) {
        is MotionGoalGeometry.Point -> { stream.int(0); writePoint(value) }
        is MotionGoalGeometry.RangeBand -> { stream.int(1); writeRangeBand(value) }
        is MotionGoalGeometry.SharedCluster -> { stream.int(2); writeSharedCluster(value) }
    }
}

internal fun StateReader.readMotionGoalGeometry(): MotionGoalGeometry = when (stream.int()) {
    0 -> readPoint()
    1 -> readRangeBand()
    2 -> readSharedCluster()
    else -> error("Invalid MotionGoalGeometry tag")
}

internal fun StateWriter.writePassageCell(value: PassageCell) {
    stream.int(value.column)
    stream.int(value.row)
}

internal fun StateReader.readPassageCell(): PassageCell = PassageCell(
    column = stream.int(),
    row = stream.int(),
)

internal fun StateWriter.writePassageOpening(value: PassageOpening) {
    stream.boolean(value.horizontal)
    stream.int(value.outward)
    stream.double(value.plane)
    stream.double(value.low)
    stream.double(value.high)
}

internal fun StateReader.readPassageOpening(): PassageOpening = PassageOpening(
    horizontal = stream.boolean(),
    outward = stream.int(),
    plane = stream.double(),
    low = stream.double(),
    high = stream.double(),
)

internal fun StateWriter.writeAttachmentSlotDefinition(value: AttachmentSlotDefinition) {
    stream.int(value.number)
    stream.double(value.x)
    stream.double(value.y)
    stream.double(value.idleHeading)
    stream.string(value.initialTypeId)
    optional(value.policy) { p ->
        stream.boolean(p.keep)
        stream.boolean(p.attackable)
        stream.boolean(p.redirect)
        stream.boolean(p.shieldOnly)
        stream.boolean(p.lock)
        stream.boolean(p.rotate)
        stream.boolean(p.reset)
        stream.boolean(p.prioritize)
        stream.boolean(p.transported)
        stream.boolean(p.bottom)
        stream.boolean(p.top)
        stream.boolean(p.lockLegs)
        stream.boolean(p.detach)
        stream.boolean(p.incomplete)
        optional(p.show) { stream.string(it) }
        stream.boolean(p.always)
        stream.boolean(p.only)
        stream.boolean(p.keepTeam)
        stream.boolean(p.unselectable)
        stream.boolean(p.untargetable)
        stream.boolean(p.canAttack)
        stream.string(p.name)
        stream.boolean(p.visible)
        stream.double(p.height)
        stream.boolean(p.unloadHere)
        stream.boolean(p.keepMovement)
        stream.boolean(p.fillVacancy)
        stream.boolean(p.hostile)
        stream.list(p.grants.toSortedMap().entries.toList()) { stream.string(it.key); stream.double(it.value) }
    }
}

internal fun StateReader.readAttachmentSlotDefinition(): AttachmentSlotDefinition = AttachmentSlotDefinition(
    number = stream.int(),
    x = stream.double(),
    y = stream.double(),
    idleHeading = stream.double(),
    initialTypeId = stream.string(),
    policy = optional { with(stream) {
        MountPolicy(boolean(), boolean(), boolean(), boolean(), boolean(), boolean(), boolean(), boolean(), boolean(),
            boolean(), boolean(), boolean(), boolean(), boolean(), optional { stream.string() }, boolean(), boolean(),
            boolean(), boolean(), boolean(), boolean(), string(), boolean(), double().also { require(it.isFinite()) }, boolean(), boolean(), boolean(),
            boolean(), list { string() to double().also { require(it.isFinite()) } }.toMap())
    } },
)

internal fun StateWriter.writeInstall(value: AttachmentOrder.Install) {
    writeAttachmentInstall(value.action)
}

internal fun StateReader.readInstall(): AttachmentOrder.Install = AttachmentOrder.Install(
    action = readAttachmentInstall(),
)

internal fun StateWriter.writeUpgrade(value: AttachmentOrder.Upgrade) {
    writeAttachmentUpgrade(value.action)
    stream.float(value.remaining)
}

internal fun StateReader.readUpgrade(): AttachmentOrder.Upgrade = AttachmentOrder.Upgrade(
    action = readAttachmentUpgrade(),
    remaining = stream.float(),
)

internal fun StateWriter.writeReclaim(value: AttachmentOrder.Reclaim) {
    writeAttachmentRemoval(value.action)
    stream.float(value.remaining)
}

internal fun StateReader.readReclaim(): AttachmentOrder.Reclaim = AttachmentOrder.Reclaim(
    action = readAttachmentRemoval(),
    remaining = stream.float(),
)

internal fun StateWriter.writeCancel(value: AttachmentOrder.Cancel) {
    writeAttachmentRemoval(value.action)
    optional(value.displacedUpgrade) { item -> writeUpgrade(item) }
}

internal fun StateReader.readCancel(): AttachmentOrder.Cancel = AttachmentOrder.Cancel(
    action = readAttachmentRemoval(),
    displacedUpgrade = optional { readUpgrade() },
)

internal fun StateWriter.writePendingOrdnance(value: PendingOrdnance) {
    stream.int(value.action.ordinal)
    stream.float(value.progress)
    optional(value.target) { item -> writePosition(item) }
}

internal fun StateReader.readPendingOrdnance(): PendingOrdnance = PendingOrdnance(
    action = stream.ordinal(OrdnanceAction.entries),
    progress = stream.float(),
    target = optional { readPosition() },
)

internal fun StateWriter.writeMechFootState(value: MechFootState) {
    writePosition(value.position)
    stream.double(value.heading)
    stream.double(value.height)
    stream.boolean(value.moving)
    stream.double(value.warmUp)
    stream.int(value.phase.ordinal)
}

internal fun StateReader.readMechFootState(): MechFootState = MechFootState(
    position = readPosition(),
    heading = stream.double(),
    height = stream.double(),
    moving = stream.boolean(),
    warmUp = stream.double(),
    phase = stream.ordinal(MechLegPhase.entries),
)

internal fun StateWriter.writePoint(value: MotionGoalGeometry.Point) {
    writePosition(value.anchor)
    stream.boolean(value.completesOnCapture)
    stream.boolean(value.allowAirRallyRing)
    stream.boolean(value.allowShortReverse)
    stream.boolean(value.brakesAtAnchor)
}

internal fun StateReader.readPoint(): MotionGoalGeometry.Point = MotionGoalGeometry.Point(
    anchor = readPosition(),
    completesOnCapture = stream.boolean(),
    allowAirRallyRing = stream.boolean(),
    allowShortReverse = stream.boolean(),
    brakesAtAnchor = stream.boolean(),
)

internal fun StateWriter.writeRangeBand(value: MotionGoalGeometry.RangeBand) {
    writePosition(value.anchor)
    stream.double(value.range)
    stream.boolean(value.completesOnCapture)
    stream.boolean(value.zeroStopOnFinalLeg)
}

internal fun StateReader.readRangeBand(): MotionGoalGeometry.RangeBand = MotionGoalGeometry.RangeBand(
    anchor = readPosition(),
    range = stream.double(),
    completesOnCapture = stream.boolean(),
    zeroStopOnFinalLeg = stream.boolean(),
)

internal fun StateWriter.writeSharedCluster(value: MotionGoalGeometry.SharedCluster) {
    writePosition(value.anchor)
    stream.boolean(value.completesOnCapture)
}

internal fun StateReader.readSharedCluster(): MotionGoalGeometry.SharedCluster = MotionGoalGeometry.SharedCluster(
    anchor = readPosition(),
    completesOnCapture = stream.boolean(),
)

internal fun StateWriter.writeAttachmentInstall(value: AttachmentInstall) {
    stream.string(value.action)
    stream.string(value.targetTypeId)
    stream.long(value.cost)
}

internal fun StateReader.readAttachmentInstall(): AttachmentInstall = AttachmentInstall(
    action = stream.string(),
    targetTypeId = stream.string(),
    cost = stream.long(),
)

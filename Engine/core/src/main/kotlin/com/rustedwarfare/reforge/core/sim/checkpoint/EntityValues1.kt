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

internal fun StateWriter.writeMutableUnit(value: MutableUnit) {
    stream.string(value.unitId)
    stream.string(value.ownerPlayerId)
    stream.string(value.typeId)
    stream.string(value.definition.id)
    writePosition(value.position)
    stream.double(value.heading)
    stream.double(value.speed)
    stream.double(value.angularVelocity)
    writeUnitNavigationState(value.nav)
    stream.int(value.movementState.ordinal)
    optional(value.health) { item -> stream.double(item) }
    stream.double(value.height)
    optional(value.objectId) { item -> stream.long(item) }
    stream.string(value.updateKey)
    stream.float(value.birthRemaining)
    stream.int(value.stateFlags)
    stream.double(value.terrainSpeedMultiplier)
    optional(value.lastAttackPathAttemptStep) { item -> stream.long(item) }
    writeUnitTaskQueue(value.taskQueue)
    optional(value.attackCommand) { item -> writeManualAttackCommand(item) }
    optional(value.combat) { item -> weaponState(item) }
    optional(value.namedWeaponSlots) { item -> stream.list(item.asList()) { item1 -> weaponState(item1) } }
    optional(value.sharedWeaponTargetId) { item -> stream.string(item) }
    optional(value.tacticalCombatTargetId) { item -> stream.string(item) }
    optional(value.submersibleRuntime) { item -> writeSubmersibleRuntime(item) }
    optional(value.flightRuntime) { item -> writeFlightRuntime(item) }
    optional(value.builderRuntime) { item -> writeBuilderRuntime(item) }
    optional(value.attachmentRuntime) { item -> writeAttachmentRuntime(item) }
    optional(value.specialRuntime) { item -> writeSpecialSystemsRuntime(item) }
    stream.double(value.localProgressTime)
    optional(value.lastAvoidHeadingDeg) { item -> stream.double(item) }
    stream.boolean(value.movementRequested)
    optional(value.ownerTeamId) { item -> stream.string(item) }
    stream.boolean(value.ownerTeamResolved)
    stream.string(value.worldId)
}

internal fun StateReader.readMutableUnit(): MutableUnit {
    val unitId = stream.string()
    val ownerPlayerId = stream.string()
    val typeId = stream.string()
    val definition = definitions.getValue(stream.string())
    val position = readPosition()
    val heading = stream.double()
    val speed = stream.double()
    val angularVelocity = stream.double()
    val nav = readUnitNavigationState()
    val movementState = stream.ordinal(MovementState.entries)
    val health = optional { stream.double() }
    val height = stream.double()
    val objectId = optional { stream.long() }
    val updateKey = stream.string()
    val birthRemaining = stream.float()
    val stateFlags = stream.int()
    val terrainSpeedMultiplier = stream.double()
    val lastAttackPathAttemptStep = optional { stream.long() }
    val taskQueue = readUnitTaskQueue()
    val attackCommand = optional { readManualAttackCommand() }
    val combat = optional { weaponState() }
    val namedWeaponSlots = optional { stream.list { weaponState() }.toTypedArray() }
    val sharedWeaponTargetId = optional { stream.string() }
    val tacticalCombatTargetId = optional { stream.string() }
    val submersibleRuntime = optional { readSubmersibleRuntime() }
    val flightRuntime = optional { readFlightRuntime() }
    val builderRuntime = optional { readBuilderRuntime() }
    val attachmentRuntime = optional { readAttachmentRuntime() }
    val specialRuntime = optional { readSpecialSystemsRuntime() }
    val localProgressTime = stream.double()
    val lastAvoidHeadingDeg = optional { stream.double() }
    val movementRequested = stream.boolean()
    val ownerTeamId = optional { stream.string() }
    val ownerTeamResolved = stream.boolean()
    val worldId = stream.string()
    return MutableUnit(
        unitId = unitId,
        ownerPlayerId = ownerPlayerId,
        typeId = typeId,
        definition = definition,
        position = position,
        heading = heading,
        speed = speed,
        angularVelocity = angularVelocity,
        nav = nav,
        movementState = movementState,
        health = health,
        height = height,
        objectId = objectId,
        updateKey = updateKey,
        birthRemaining = birthRemaining,
        stateFlags = stateFlags,
        terrainSpeedMultiplier = terrainSpeedMultiplier,
        lastAttackPathAttemptStep = lastAttackPathAttemptStep,
        taskQueue = taskQueue,
        attackCommand = attackCommand,
        combat = combat,
        namedWeaponSlots = namedWeaponSlots,
        sharedWeaponTargetId = sharedWeaponTargetId,
        tacticalCombatTargetId = tacticalCombatTargetId,
        submersibleRuntime = submersibleRuntime,
        flightRuntime = flightRuntime,
        builderRuntime = builderRuntime,
        attachmentRuntime = attachmentRuntime,
        specialRuntime = specialRuntime,
        _localProgressTime = localProgressTime,
        _lastAvoidHeadingDeg = lastAvoidHeadingDeg,
        ownerTeamId = ownerTeamId,
        worldId = worldId,
    ).apply {
        setMovementRequestedRaw(movementRequested)
        this.ownerTeamResolved = ownerTeamResolved
    }
}

internal fun StateWriter.writeMutableProjectile(value: MutableProjectile) {
    stream.long(value.objectId)
    stream.string(value.sourceUnitId)
    optional(value.targetUnitId) { item -> stream.string(item) }
    writePosition(value.position)
    stream.double(value.heading)
    stream.double(value.remainingLife)
    writePosition(value.offset)
    stream.float(value.scatter)
    stream.double(value.speed)
    stream.double(value.damage)
    stream.double(value.height)
    stream.float(value.age)
    stream.float(value.deflectionHealth)
    stream.boolean(value.intercepted)
    stream.boolean(value.instant)
    stream.boolean(value.nonDeflectable)
    optional(value.ground) { item -> writeGroundShot(item) }
    stream.float(value.verticalSpeed)
    optional(value.groundDistanceSquared) { item -> stream.float(item) }
    optional(value.missile) { item -> writeNativeMissileProfile(item) }
    stream.boolean(value.missileReachedApex)
    stream.float(value.missileRawAz)
    optional(value.expansion) { item -> writeAreaExpansion(item) }
    optional(value.sourceWeaponName) { item -> stream.string(item) }
    optional(value.nuclearTarget) { item -> writePosition(item) }
    optional(value.acceleration) { item -> writeLinearProjectileAcceleration(item) }
    optional(value.splash) { item -> writeOrdinarySplashProfile(item) }
    stream.boolean(value.retargetOnDeath)
    optional(value.ballistic) { item -> writeCustomBallisticProfile(item) }
    stream.boolean(value.ballisticReachedApex)
    stream.float(value.ballisticRawAz)
    writeProjectileAppearance(value.appearance)
    stream.boolean(value.lightning)
    stream.boolean(value.hitApplied)
    optional(value.lightningSegment) { item -> writeLightningSegment(item) }
    writeProjectileDamageModifiers(value.damageModifiers)
    stream.boolean(value.beam)
    optional(value.beamSegment) { item -> writeBeamSegment(item) }
    stream.boolean(value.alwaysVisibleInFog)
    stream.boolean(value.revealFogPending)
    stream.boolean(value.nukeTagged)
    optional(value.interception) { item -> writeInterceptionCourse(item) }
    optional(value.scoutPayload) { item -> writeScoutPayload(item) }
    optional(value.sourceOwnerId) { item -> stream.string(item) }
    optional(value.attachmentRetargetMount) { item -> writeAttachmentRetargetMount(item) }
    optional(value.steering) { item -> writeProjectileSteering(item) }
    optional(value.endOfLife) { item -> writeProjectileProfile(item) }
    stream.boolean(value.derivedOnExpiry)
    optional(value.hitSound) { item -> writeFireSoundProfile(item) }
    stream.boolean(value.laserEffect)
    stream.boolean(value.instantReuseLast)
    stream.boolean(value.alive)
    stream.boolean(value.countedAsInFlightNuke)
    stream.string(value.worldId)
    value.damageModifiers.effects?.flight?.course?.let { course ->
        if (course.delay > 0) stream.double(value.startDelay)
        if (course.keepHits) stream.list(value.areaHits) { stream.string(it) }
    }
}

internal fun StateReader.readMutableProjectile(): MutableProjectile = MutableProjectile(
    objectId = stream.long(),
    sourceUnitId = stream.string(),
    targetUnitId = optional { stream.string() },
    position = readPosition(),
    heading = stream.double(),
    remainingLife = stream.double(),
    offset = readPosition(),
    scatter = stream.float(),
    speed = stream.double(),
    damage = stream.double(),
    height = stream.double(),
    age = stream.float(),
    deflectionHealth = stream.float(),
    intercepted = stream.boolean(),
    instant = stream.boolean(),
    nonDeflectable = stream.boolean(),
    ground = optional { readGroundShot() },
    verticalSpeed = stream.float(),
    groundDistanceSquared = optional { stream.float() },
    missile = optional { readNativeMissileProfile() },
    missileReachedApex = stream.boolean(),
    missileRawAz = stream.float(),
    expansion = optional { readAreaExpansion() },
    sourceWeaponName = optional { stream.string() },
    nuclearTarget = optional { readPosition() },
    acceleration = optional { readLinearProjectileAcceleration() },
    splash = optional { readOrdinarySplashProfile() },
    retargetOnDeath = stream.boolean(),
    ballistic = optional { readCustomBallisticProfile() },
    ballisticReachedApex = stream.boolean(),
    ballisticRawAz = stream.float(),
    appearance = readProjectileAppearance(),
    lightning = stream.boolean(),
    hitApplied = stream.boolean(),
    lightningSegment = optional { readLightningSegment() },
    damageModifiers = readProjectileDamageModifiers(),
    beam = stream.boolean(),
    beamSegment = optional { readBeamSegment() },
    alwaysVisibleInFog = stream.boolean(),
    revealFogPending = stream.boolean(),
    nukeTagged = stream.boolean(),
    interception = optional { readInterceptionCourse() },
    scoutPayload = optional { readScoutPayload() },
    sourceOwnerId = optional { stream.string() },
    attachmentRetargetMount = optional { readAttachmentRetargetMount() },
    steering = optional { readProjectileSteering() },
    endOfLife = optional { readProjectileProfile() },
    derivedOnExpiry = stream.boolean(),
    hitSound = optional { readFireSoundProfile() },
    laserEffect = stream.boolean(),
    instantReuseLast = stream.boolean(),
    alive = stream.boolean(),
    countedAsInFlightNuke = stream.boolean(),
    worldId = stream.string(),
).also { shot ->
    shot.damageModifiers.effects?.flight?.course?.let { course ->
        if (course.delay > 0) shot.startDelay = stream.double().also { require(it in 0.0..course.delay) }
        if (course.keepHits) shot.areaHits = stream.list { stream.string() }.toSet()
    }
}

internal fun StateWriter.writeMutableCombat(value: MutableCombat) {
    stream.double(value.turretHeading)
    stream.double(value.angularVelocity)
    stream.double(value.cooldown)
    optional(value.targetId) { item -> stream.string(item) }
    writePosition(value.offset)
    stream.int(value.randomCounter)
    stream.double(value.idleBaseHeading)
    stream.float(value.idleTimer)
    stream.double(value.idleOffset)
    stream.int(value.idleDirection)
    stream.boolean(value.idleReached)
    stream.float(value.idleHold)
    stream.boolean(value.oddShot)
    stream.float(value.patrolSearchTimer)
    stream.float(value.patrolDispatchTimer)
    stream.double(value.warmup)
    stream.boolean(value.aimReady)
}

internal fun StateReader.readMutableCombat(): MutableCombat = MutableCombat(
    turretHeading = stream.double(),
    angularVelocity = stream.double(),
    cooldown = stream.double(),
    targetId = optional { stream.string() },
    offset = readPosition(),
    randomCounter = stream.int(),
    idleBaseHeading = stream.double(),
    idleTimer = stream.float(),
    idleOffset = stream.double(),
    idleDirection = stream.int(),
    idleReached = stream.boolean(),
    idleHold = stream.float(),
    oddShot = stream.boolean(),
    patrolSearchTimer = stream.float(),
    patrolDispatchTimer = stream.float(),
    warmup = stream.double(),
    aimReady = stream.boolean(),
)

internal fun StateWriter.writeUnitTask(value: UnitTask) {
    stream.int(value.kind.ordinal)
    stream.string(value.actionId)
    optional(value.target) { item -> writePosition(item) }
    optional(value.targetUnitId) { item -> stream.string(item) }
    optional(value.atStep) { item -> stream.long(item) }
    optional(value.buildingTypeId) { item -> stream.string(item) }
    optional(value.buildingNonce) { item -> stream.string(item) }
    stream.boolean(value.automaticRepair)
    stream.float(value.extraWorkRange)
    optional(value.blueprintId) { item -> stream.string(item) }
    stream.boolean(value.startsAfterFactoryExit)
    stream.boolean(value.factoryExit)
    optional(value.motionContract) { item -> writeMotionContract(item) }
    stream.boolean(value.cohortEscort)
    stream.boolean(value.guardReturningToAnchor)
    stream.boolean(value.queuedPendingStart)
    optional(value.cohortMissionId) { item -> stream.long(item) }
    optional(value.patrolLegId) { item -> stream.int(item) }
    stream.int(value.rallyTier.ordinal)
    optional(value.rallyTimeoutSteps) { item -> stream.long(item) }
    optional(value.formationTargetHeading) { item -> stream.double(item) }
    optional(value.rallyApproachLinkId) { item -> stream.string(item) }
    optional(value.remainingModTime) { item -> stream.double(item) }
}

internal fun StateReader.readUnitTask(): UnitTask = UnitTask(
    kind = stream.ordinal(UnitTaskKind.entries),
    actionId = stream.string(),
    target = optional { readPosition() },
    targetUnitId = optional { stream.string() },
    atStep = optional { stream.long() },
    buildingTypeId = optional { stream.string() },
    buildingNonce = optional { stream.string() },
    automaticRepair = stream.boolean(),
    extraWorkRange = stream.float(),
    blueprintId = optional { stream.string() },
    startsAfterFactoryExit = stream.boolean(),
    factoryExit = stream.boolean(),
    motionContract = optional { readMotionContract() },
    cohortEscort = stream.boolean(),
    guardReturningToAnchor = stream.boolean(),
    queuedPendingStart = stream.boolean(),
    cohortMissionId = optional { stream.long() },
    patrolLegId = optional { stream.int() },
    rallyTier = stream.ordinal(RallyThresholdTier.entries),
    rallyTimeoutSteps = optional { stream.long() },
    formationTargetHeading = optional { stream.double() },
    rallyApproachLinkId = optional { stream.string() },
    remainingModTime = optional { stream.double().also { require(it.isFinite() && it >= 0) } },
)

internal fun StateWriter.writeTemporaryVision(value: TemporaryVision) {
    stream.string(value.owner)
    writePosition(value.position)
    stream.float(value.remaining)
}

internal fun StateReader.readTemporaryVision(): TemporaryVision = TemporaryVision(
    owner = stream.string(),
    position = readPosition(),
    remaining = stream.float(),
)

internal fun StateWriter.writePassageEntry(value: PassageEntry) {
    writeNarrowPassage(value.passage)
    stream.int(value.side)
    stream.int(value.terrainType.ordinal)
    stream.string(value.commandId)
    stream.long(value.waitingSince)
    stream.boolean(value.admitted)
    stream.boolean(value.entered)
    optional(value.surveyWidth) { item -> stream.double(item) }
    planning(value.terrain)
    stream.boolean(value.wasWaitingAtMouth)
}

internal fun StateReader.readPassageEntry(): PassageEntry = PassageEntry(
    passage = readNarrowPassage(),
    side = stream.int(),
    terrainType = stream.ordinal(MovementType.entries),
    commandId = stream.string(),
    waitingSince = stream.long(),
    admitted = stream.boolean(),
    entered = stream.boolean(),
    surveyWidth = optional { stream.double() },
    terrain = planning(),
    wasWaitingAtMouth = stream.boolean(),
)

internal fun StateWriter.writeFogKnowledgeState(value: FogKnowledgeState) {
    knowledge(value.snapshot)
    stream.int(value.movementType.ordinal)
    stream.list(value.fixedKnown) { item -> stream.int(item.first); stream.int(item.second) }
}

internal fun StateReader.readFogKnowledgeState(): FogKnowledgeState = FogKnowledgeState(
    snapshot = knowledge(),
    movementType = stream.ordinal(MovementType.entries),
    fixedKnown = LinkedHashSet(stream.list { Pair(stream.int(), stream.int()) }),
)

internal fun StateWriter.writeCellKnowledge(value: CellKnowledge) {
    stream.boolean(value.visible)
    optional(value.lastKnownBlocked) { item -> stream.boolean(item) }
    optional(value.lastKnownGroundGid) { item -> stream.int(item) }
}

internal fun StateReader.readCellKnowledge(): CellKnowledge = CellKnowledge(
    visible = stream.boolean(),
    lastKnownBlocked = optional { stream.boolean() },
    lastKnownGroundGid = optional { stream.int() },
)

internal fun StateWriter.writeUnitNavigationState(value: UnitNavigationState) {
    optional(value.moveTarget) { item -> writePosition(item) }
    optional(value.motionContract) { item -> writeMotionContract(item) }
    optional(value.nearestMoveTarget) { item -> writePosition(item) }
    stream.boolean(value.nearestMoveIsGroup)
    optional(value.moveArrival) { item -> writeMoveArrival(item) }
    stream.list(value.pathPoints) { item -> writePosition(item) }
    optional(value.originMoveId) { item -> stream.string(item) }
    optional(value.originAtStep) { item -> stream.long(item) }
    stream.long(value.lastPlannedKnowledgeRevision)
    stream.long(value.lastPlannedBuildingRevision)
    stream.double(value.nearTargetTime)
    optional(value.routeContinuation) { item -> writeRouteContinuation(item) }
    stream.long(value.stalledRouteTicks)
    stream.long(value.hardContactLimitedTicks)
    stream.boolean(value.routeTranslationClipped)
    stream.boolean(value.followsManeuverRoute)
    optional(value.maneuverTurnWaypoint) { item -> writePosition(item) }
    optional(value.lastManeuverContactRepair) { item -> stream.long(item) }
    stream.list(value.routeOccupantIds) { item -> stream.string(item) }
    optional(value.passageEntry) { item -> passage(item) }
    optional(value.landingMember) { item -> writeLandingMember(item) }
    stream.long(value.adoptedRouteRevision)
    stream.double(value.terrainCorrectionTime)
    stream.int(value.terrainClearSteps)
    stream.boolean(value.terrainOnlyStall)
    optional(value.optimisticSteerTarget) { item -> writePosition(item) }
    stream.boolean(value.cohortEscortYielding)
    stream.long(value.repairBackoffStep)
    stream.int(value.repairConsecutiveFailures)
    optional(value.progressAnchorPos) { item -> writePosition(item) }
    stream.long(value.progressAnchorStep)
    optional(value.kTurnState) { item -> writeReactiveKTurnState(item) }
    stream.int(value.forwardArcBlockedTicks)
    stream.boolean(value.directReverseBlocked)
    stream.int(value.directReverseStallTicks)
    stream.long(value.directReverseGearCooldownUntilStep)
    stream.int(value.consecutiveContactRollbacks)
    stream.long(value.startFloorBackoffUntilStep)
    stream.boolean(value.flowBypassActive)
    writeNavigationRequestAudit(value.requestAudit)
}

internal fun StateReader.readUnitNavigationState(): UnitNavigationState = UnitNavigationState(
    moveTarget = optional { readPosition() },
    motionContract = optional { readMotionContract() },
    nearestMoveTarget = optional { readPosition() },
    nearestMoveIsGroup = stream.boolean(),
    moveArrival = optional { readMoveArrival() },
    pathPoints = stream.list { readPosition() },
    originMoveId = optional { stream.string() },
    originAtStep = optional { stream.long() },
    lastPlannedKnowledgeRevision = stream.long(),
    lastPlannedBuildingRevision = stream.long(),
    nearTargetTime = stream.double(),
    routeContinuation = optional { readRouteContinuation() },
    stalledRouteTicks = stream.long(),
    hardContactLimitedTicks = stream.long(),
    routeTranslationClipped = stream.boolean(),
    followsManeuverRoute = stream.boolean(),
    maneuverTurnWaypoint = optional { readPosition() },
    lastManeuverContactRepair = optional { stream.long() },
    routeOccupantIds = stream.list { stream.string() },
    passageEntry = optional { passage() },
    landingMember = optional { readLandingMember() },
    adoptedRouteRevision = stream.long(),
    terrainCorrectionTime = stream.double(),
    terrainClearSteps = stream.int(),
    terrainOnlyStall = stream.boolean(),
    optimisticSteerTarget = optional { readPosition() },
    cohortEscortYielding = stream.boolean(),
    repairBackoffStep = stream.long(),
    repairConsecutiveFailures = stream.int(),
    progressAnchorPos = optional { readPosition() },
    progressAnchorStep = stream.long(),
    kTurnState = optional { readReactiveKTurnState() },
    forwardArcBlockedTicks = stream.int(),
    directReverseBlocked = stream.boolean(),
    directReverseStallTicks = stream.int(),
    directReverseGearCooldownUntilStep = stream.long(),
    consecutiveContactRollbacks = stream.int(),
    startFloorBackoffUntilStep = stream.long(),
    flowBypassActive = stream.boolean(),
    requestAudit = readNavigationRequestAudit(),
)

internal fun StateWriter.writeManualAttackCommand(value: ManualAttackCommand) {
    stream.string(value.targetUnitId)
    stream.string(value.actionId)
    optional(value.atStep) { item -> stream.long(item) }
}

internal fun StateReader.readManualAttackCommand(): ManualAttackCommand = ManualAttackCommand(
    targetUnitId = stream.string(),
    actionId = stream.string(),
    atStep = optional { stream.long() },
)

internal fun StateWriter.writeSubmersibleRuntime(value: SubmersibleRuntime) {
    stream.boolean(value.surfaceIntent)
    stream.float(value.verticalSpeed)
    stream.boolean(value.surfacePresentation)
    optional(value.amphibiousState) { item -> writeAmphibiousJetState(item) }
}

internal fun StateReader.readSubmersibleRuntime(): SubmersibleRuntime = SubmersibleRuntime(
    surfaceIntent = stream.boolean(),
    verticalSpeed = stream.float(),
    surfacePresentation = stream.boolean(),
    amphibiousState = optional { readAmphibiousJetState() },
)

internal fun StateWriter.writeFlightRuntime(value: FlightRuntime) {
    stream.double(value.heightPhase)
    stream.float(value.flightIdleTime)
    optional(value.bomberApproach) { item -> writeBomberApproach(item) }
    writePosition(value.flightVelocity)
    stream.double(value.rotorPhase)
    stream.double(value.rotorHeightOffset)
    stream.boolean(value.flightLanded)
    stream.boolean(value.flightLandedInWater)
    stream.float(value.sinkSpeed)
    stream.boolean(value.waterSettled)
}

internal fun StateReader.readFlightRuntime(): FlightRuntime = FlightRuntime(
    heightPhase = stream.double(),
    flightIdleTime = stream.float(),
    bomberApproach = optional { readBomberApproach() },
    flightVelocity = readPosition(),
    rotorPhase = stream.double(),
    rotorHeightOffset = stream.double(),
    flightLanded = stream.boolean(),
    flightLandedInWater = stream.boolean(),
    sinkSpeed = stream.float(),
    waterSettled = stream.boolean(),
)

internal fun StateWriter.writeBuilderRuntime(value: BuilderRuntime) {
    stream.float(value.constructionProgress)
    stream.float(value.constructionElapsed)
    stream.int(value.constructionRetryTime)
    stream.float(value.constructionPreparation)
    stream.boolean(value.constructionWorking)
    optional(value.nanoHeading) { item -> stream.double(item) }
    stream.boolean(value.previousWorkTargetActive)
    stream.float(value.repairScanElapsed)
    stream.boolean(value.reclaimed)
    stream.float(value.incomeElapsed)
    stream.boolean(value.productionSide)
    optional(value.factoryRally) { item -> writePosition(item) }
    stream.long(value.autoRecruitCooldownUntilStep)
    stream.long(value.autoRebalanceCooldownUntilStep)
    stream.long(value.touchdownYieldWaitStartStep)
    optional(value.touchdownYieldWaitBlueprintId) { item -> stream.string(item) }
    stream.list(value.autoUpgradeChain) { item -> stream.string(item) }
}

internal fun StateReader.readBuilderRuntime(): BuilderRuntime = BuilderRuntime(
    constructionProgress = stream.float(),
    constructionElapsed = stream.float(),
    constructionRetryTime = stream.int(),
    constructionPreparation = stream.float(),
    constructionWorking = stream.boolean(),
    nanoHeading = optional { stream.double() },
    previousWorkTargetActive = stream.boolean(),
    repairScanElapsed = stream.float(),
    reclaimed = stream.boolean(),
    incomeElapsed = stream.float(),
    productionSide = stream.boolean(),
    factoryRally = optional { readPosition() },
    autoRecruitCooldownUntilStep = stream.long(),
    autoRebalanceCooldownUntilStep = stream.long(),
    touchdownYieldWaitStartStep = stream.long(),
    touchdownYieldWaitBlueprintId = optional { stream.string() },
    autoUpgradeChain = stream.list { stream.string() },
)

internal fun StateWriter.writeAttachmentRuntime(value: AttachmentRuntime) {
    optional(value.attachment) { item -> writeAttachmentBinding(item) }
    stream.boolean(value.sandboxPreservesPositiveAttachmentHealth)
    stream.map(value.attachmentIds) { key, item -> stream.int(key); stream.string(item) }
    stream.map(value.attachmentOffsets) { key, item -> stream.int(key); writePosition(item) }
    stream.float(value.openingFallSpeed)
    optional(value.selectedAttachmentSlot) { item -> stream.int(item) }
    optional(value.attachmentMoveSpeed) { item -> stream.double(item) }
    optional(value.attachmentOrder) { item -> writeAttachmentOrder(item) }
    stream.float(value.attachmentCooldown)
    stream.float(value.attachmentAutomaticCooldown)
    stream.boolean(value.attachmentLaserExhausted)
    writeAttachmentInterceptorState(value.attachmentInterceptor)
    optional(value.blinkRequest) { item -> writePosition(item) }
    stream.double(value.blinkCooldownUntil)
    stream.boolean(value.blinkUnlocked)
    optional(value.spiderBlink) { item -> writeSpiderBlink(item) }
}

internal fun StateReader.readAttachmentRuntime(): AttachmentRuntime = AttachmentRuntime(
    attachment = optional { readAttachmentBinding() },
    sandboxPreservesPositiveAttachmentHealth = stream.boolean(),
    attachmentIds = stream.map { stream.int() to stream.string() },
    attachmentOffsets = stream.map { stream.int() to readPosition() },
    openingFallSpeed = stream.float(),
    selectedAttachmentSlot = optional { stream.int() },
    attachmentMoveSpeed = optional { stream.double() },
    attachmentOrder = optional { readAttachmentOrder() },
    attachmentCooldown = stream.float(),
    attachmentAutomaticCooldown = stream.float(),
    attachmentLaserExhausted = stream.boolean(),
    attachmentInterceptor = readAttachmentInterceptorState(),
    blinkRequest = optional { readPosition() },
    blinkCooldownUntil = stream.double(),
    blinkUnlocked = stream.boolean(),
    spiderBlink = optional { readSpiderBlink() },
)

internal fun StateWriter.writeSpecialSystemsRuntime(value: SpecialSystemsRuntime) {
    optional(value.productionOrigin) { item -> writeProducedOrigin(item) }
    optional(value.scoutOrigin) { item -> writeScoutOrigin(item) }
    optional(value.carriedBy) { item -> stream.string(item) }
    optional(value.transportState) { item -> writeTransportState(item) }
    optional(value.transportExit) { item -> writeTransportExitObservation(item) }
    stream.boolean(value.nativeTransportPlacement)
    writeCustomActionState(value.customActionState)
    writeOrdnanceState(value.ordnance)
    optional(value.pointDefense) { item -> writeMutablePointDefense(item) }
    stream.float(value.shield)
    stream.float(value.shieldDisplayDamage)
    stream.float(value.energy)
    stream.boolean(value.energyRecharging)
    optional(value.mechState) { item -> writeMechState(item) }
    stream.boolean(value.destroyedWithoutHealth)
    stream.boolean(value.immortalTarget)
    stream.boolean(value.exhibitionPedestal)
    stream.boolean(value.pacifistShowcase)
    stream.boolean(value.exhibitionHoldPosition)
    stream.boolean(value.exhibitionKeepAlive)
}

internal fun StateReader.readSpecialSystemsRuntime(): SpecialSystemsRuntime = SpecialSystemsRuntime(
    productionOrigin = optional { readProducedOrigin() },
    scoutOrigin = optional { readScoutOrigin() },
    carriedBy = optional { stream.string() },
    transportState = optional { readTransportState() },
    transportExit = optional { readTransportExitObservation() },
    nativeTransportPlacement = stream.boolean(),
    customActionState = readCustomActionState(),
    ordnance = readOrdnanceState(),
    pointDefense = optional { readMutablePointDefense() },
    shield = stream.float(),
    shieldDisplayDamage = stream.float(),
    energy = stream.float(),
    energyRecharging = stream.boolean(),
    mechState = optional { readMechState() },
    destroyedWithoutHealth = stream.boolean(),
    immortalTarget = stream.boolean(),
    exhibitionPedestal = stream.boolean(),
    pacifistShowcase = stream.boolean(),
    exhibitionHoldPosition = stream.boolean(),
    exhibitionKeepAlive = stream.boolean(),
)

internal fun StateWriter.writeGroundShot(value: GroundShot) {
    stream.float(value.x)
    stream.float(value.y)
    stream.float(value.height)
    writeGroundProjectileProfile(value.profile)
}

internal fun StateReader.readGroundShot(): GroundShot = GroundShot(
    x = stream.float(),
    y = stream.float(),
    height = stream.float(),
    profile = readGroundProjectileProfile(),
)

internal fun StateWriter.writeNativeMissileProfile(value: NativeMissileProfile) {
    stream.float(value.targetSpeed)
    stream.float(value.acceleration)
    stream.float(value.climbThreshold)
    stream.float(value.apex)
    stream.float(value.verticalSpeed)
    stream.float(value.retargetRadius)
    stream.float(value.retargetForward)
}

internal fun StateReader.readNativeMissileProfile(): NativeMissileProfile = NativeMissileProfile(
    targetSpeed = stream.float(),
    acceleration = stream.float(),
    climbThreshold = stream.float(),
    apex = stream.float(),
    verticalSpeed = stream.float(),
    retargetRadius = stream.float(),
    retargetForward = stream.float(),
)

internal fun StateWriter.writeAreaExpansion(value: AreaExpansion) {
    writeDeathExplosionProfile(value.profile)
    stream.float(value.remaining)
    stream.float(value.radius)
    stream.list(value.hitUnitIds) { item -> stream.string(item) }
}

internal fun StateReader.readAreaExpansion(): AreaExpansion = AreaExpansion(
    profile = readDeathExplosionProfile(),
    remaining = stream.float(),
    radius = stream.float(),
    hitUnitIds = stream.list { stream.string() }.toCollection(OrderedIds()),
)

internal fun StateWriter.writeLinearProjectileAcceleration(value: LinearProjectileAcceleration) {
    stream.double(value.targetSpeed)
    stream.double(value.acceleration)
}

internal fun StateReader.readLinearProjectileAcceleration(): LinearProjectileAcceleration = LinearProjectileAcceleration(
    targetSpeed = stream.double(),
    acceleration = stream.double(),
)

internal fun StateWriter.writeOrdinarySplashProfile(value: OrdinarySplashProfile) {
    stream.float(value.damage)
    stream.float(value.radius)
}

internal fun StateReader.readOrdinarySplashProfile(): OrdinarySplashProfile = OrdinarySplashProfile(
    damage = stream.float(),
    radius = stream.float(),
)

internal fun StateWriter.writeCustomBallisticProfile(value: CustomBallisticProfile) {
    stream.float(value.delayMoveHeight)
    stream.float(value.apex)
    stream.float(value.verticalSpeed)
}

internal fun StateReader.readCustomBallisticProfile(): CustomBallisticProfile = CustomBallisticProfile(
    delayMoveHeight = stream.float(),
    apex = stream.float(),
    verticalSpeed = stream.float(),
)

internal fun StateWriter.writeProjectileAppearance(value: ProjectileAppearance) {
    stream.string(value.name)
    stream.int(value.red)
    stream.int(value.green)
    stream.int(value.blue)
    stream.float(value.drawSize)
    optional(value.colorHex) { item -> stream.string(item) }
    optional(value.imageKey) { item -> stream.string(item) }
    optional(value.drawType) { item -> stream.int(item) }
    optional(value.frame) { item -> stream.int(item) }
    stream.boolean(value.largeHitEffect)
}

internal fun StateReader.readProjectileAppearance(): ProjectileAppearance = ProjectileAppearance(
    name = stream.string(),
    red = stream.int(),
    green = stream.int(),
    blue = stream.int(),
    drawSize = stream.float(),
    colorHex = optional { stream.string() },
    imageKey = optional { stream.string() },
    drawType = optional { stream.int() },
    frame = optional { stream.int() },
    largeHitEffect = stream.boolean(),
)

internal fun StateWriter.writeLightningSegment(value: LightningSegment) {
    writePosition(value.end)
    stream.double(value.endHeight)
}

internal fun StateReader.readLightningSegment(): LightningSegment = LightningSegment(
    end = readPosition(),
    endHeight = stream.double(),
)

internal fun StateWriter.writeProjectileDamageModifiers(value: ProjectileDamageModifiers) {
    stream.double(value.shieldDamage)
    stream.double(value.shieldDeflection)
    stream.double(value.building)
    stream.double(value.piercing)
    stream.int(value.depth)
    optional(value.effects) { effect ->
        stream.string(effect.ownerType)
        stream.string(effect.name)
    }
    optional(value.parentAnchor) { writePosition(it) }
}

internal fun StateReader.readProjectileDamageModifiers(): ProjectileDamageModifiers = ProjectileDamageModifiers(
    shieldDamage = stream.double(),
    shieldDeflection = stream.double(),
    building = stream.double(),
    piercing = stream.double().also { require(it.isFinite()) },
    depth = stream.int().also { require(it in 0..10000) },
    effects = optional {
        checkNotNull(definitions.getValue(stream.string()).projectileTable.getValue(stream.string()).damageModifiers.effects)
    },
    parentAnchor = optional { readPosition() },
)

internal fun StateWriter.writeBeamSegment(value: BeamSegment) {
    writePosition(value.end)
    stream.double(value.endHeight)
    stream.float(value.textureOffset)
    optional(value.resourceUnitType) { item -> stream.string(item) }
    optional(value.visibleSourceUnitId) { item -> stream.string(item) }
}

internal fun StateReader.readBeamSegment(): BeamSegment = BeamSegment(
    end = readPosition(),
    endHeight = stream.double(),
    textureOffset = stream.float(),
    resourceUnitType = optional { stream.string() },
    visibleSourceUnitId = optional { stream.string() },
)

internal fun StateWriter.writeInterceptionCourse(value: InterceptionCourse) {
    stream.long(value.targetId)
    stream.boolean(value.custom)
    writePosition(value.launchTarget)
    writePosition(value.position)
    stream.float(value.height)
}

internal fun StateReader.readInterceptionCourse(): InterceptionCourse = InterceptionCourse(
    targetId = stream.long(),
    custom = stream.boolean(),
    launchTarget = readPosition(),
    position = readPosition(),
    height = stream.float(),
)

internal fun StateWriter.writeScoutPayload(value: ScoutPayload) {
    writePosition(value.target)
    stream.int(value.stage.ordinal)
    stream.string(value.payloadUnitTypeId)
}

internal fun StateReader.readScoutPayload(): ScoutPayload = ScoutPayload(
    target = readPosition(),
    stage = stream.ordinal(ScoutPayloadStage.entries),
    payloadUnitTypeId = stream.string(),
)

internal fun StateWriter.writeAttachmentRetargetMount(value: AttachmentRetargetMount) {
    stream.int(value.index)
    writeNamedWeaponDefinition(value.weapon)
}

internal fun StateReader.readAttachmentRetargetMount(): AttachmentRetargetMount = AttachmentRetargetMount(
    index = stream.int(),
    weapon = readNamedWeaponDefinition(),
)

internal fun StateWriter.writeProjectileSteering(value: ProjectileSteering) {
    stream.double(value.turnRate)
    optional(value.nearTurnRate) { item -> stream.double(item) }
}

internal fun StateReader.readProjectileSteering(): ProjectileSteering = ProjectileSteering(
    turnRate = stream.double(),
    nearTurnRate = optional { stream.double() },
)

internal fun StateWriter.writeFireSoundProfile(value: FireSoundProfile) {
    stream.string(value.eventId)
    stream.float(value.volume)
    stream.float(value.pitch)
    writeSoundPitchRange(value.pitchRange)
}

internal fun StateReader.readFireSoundProfile(): FireSoundProfile = FireSoundProfile(
    eventId = stream.string(),
    volume = stream.float(),
    pitch = stream.float(),
    pitchRange = readSoundPitchRange(),
)

internal fun StateWriter.writeMotionContract(value: MotionContract) {
    writeMotionGoalGeometry(value.goal)
    stream.boolean(value.allowPassageYield)
    stream.int(value.traversalMode.ordinal)
    stream.boolean(value.enableLocalAvoidance)
    stream.boolean(value.allowsManeuverFollow)
    stream.boolean(value.preparesRouteSuccessor)
    stream.boolean(value.tracksRouteStall)
    stream.boolean(value.tracksHardContactLimit)
    optional(value.gatheringTarget) { item -> writePosition(item) }
    stream.boolean(value.isBoardingApproach)
}

internal fun StateReader.readMotionContract(): MotionContract = MotionContract(
    goal = readMotionGoalGeometry(),
    allowPassageYield = stream.boolean(),
    traversalMode = stream.ordinal(TraversalMode.entries),
    enableLocalAvoidance = stream.boolean(),
    allowsManeuverFollow = stream.boolean(),
    preparesRouteSuccessor = stream.boolean(),
    tracksRouteStall = stream.boolean(),
    tracksHardContactLimit = stream.boolean(),
    gatheringTarget = optional { readPosition() },
    isBoardingApproach = stream.boolean(),
)

internal fun StateWriter.writeNarrowPassage(value: NarrowPassage) {
    stream.list(value.cells) { item -> writePassageCell(item) }
    stream.list(value.mouths) { item -> writePassageOpening(item) }
    stream.double(value.width)
    stream.int(value.tileWidth)
    stream.int(value.tileHeight)
}

internal fun StateReader.readNarrowPassage(): NarrowPassage = NarrowPassage(
    cells = LinkedHashSet(stream.list { readPassageCell() }),
    mouths = stream.list { readPassageOpening() },
    width = stream.double(),
    tileWidth = stream.int(),
    tileHeight = stream.int(),
)

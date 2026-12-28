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

internal fun StateWriter.writeKinematicsExperimentConfig(value: KinematicsExperimentConfig) {
    stream.boolean(value.enableOrca)
    stream.int(value.orcaMaxNeighbors)
    stream.boolean(value.adaptiveOpenWaterNeighbors)
    stream.boolean(value.enableSoftSeparation)
    stream.int(value.envelopeMode.ordinal)
    stream.boolean(value.enableFlowGateCongestion)
    stream.int(value.avoidanceThreads)
}

internal fun StateReader.readKinematicsExperimentConfig(): KinematicsExperimentConfig = KinematicsExperimentConfig(
    enableOrca = stream.boolean(),
    orcaMaxNeighbors = stream.int(),
    adaptiveOpenWaterNeighbors = stream.boolean(),
    enableSoftSeparation = stream.boolean(),
    envelopeMode = stream.ordinal(EnvelopeMode.entries),
    enableFlowGateCongestion = stream.boolean(),
    avoidanceThreads = stream.int(),
)

internal fun StateWriter.writeActionResult(value: ActionResult) {
    when (value) {
        is ActionResult.Accepted -> { stream.int(0); writeAccepted(value) }
        is ActionResult.Rejected -> { stream.int(1); writeRejected(value) }
    }
}

internal fun StateReader.readActionResult(): ActionResult = when (stream.int()) {
    0 -> readAccepted()
    1 -> readRejected()
    else -> error("Invalid ActionResult tag")
}

internal fun StateWriter.writeProjectileEventObservation(value: ProjectileEventObservation) {
    stream.string(value.kind)
    writeProjectileObservation(value.projectile)
    optional(value.damage) { item -> stream.double(item) }
    optional(value.interceptorUnitId) { item -> stream.string(item) }
}

internal fun StateReader.readProjectileEventObservation(): ProjectileEventObservation = ProjectileEventObservation(
    kind = stream.string(),
    projectile = readProjectileObservation(),
    damage = optional { stream.double() },
    interceptorUnitId = optional { stream.string() },
)

internal fun StateWriter.writeSoundTriggerObservation(value: SoundTriggerObservation) {
    stream.string(value.eventId)
    writePosition(value.position)
    stream.float(value.volume)
    stream.float(value.pitch)
    optional(value.recipients) { seats -> stream.list(seats) { string(it) } }
    optional(value.worldId) { stream.string(it) }
}

internal fun StateReader.readSoundTriggerObservation(): SoundTriggerObservation = SoundTriggerObservation(
    eventId = stream.string(),
    position = readPosition(),
    volume = stream.float(),
    pitch = stream.float(),
    recipients = optional { stream.list { string() }.toSet() },
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeCohortMissionEvent(value: CohortMissionEvent) {
    stream.int(value.kind.ordinal)
    stream.long(value.missionId)
    stream.string(value.ownerPlayerId)
    stream.long(value.stepIndex)
    optional(value.rallyTier) { item -> stream.int(item.ordinal) }
    optional(value.releaseReason) { item -> stream.int(item.ordinal) }
    stream.int(value.arrivedCount)
    stream.int(value.effectiveCount)
    stream.int(value.missingShortfallCount)
}

internal fun StateReader.readCohortMissionEvent(): CohortMissionEvent = CohortMissionEvent(
    kind = stream.ordinal(CohortMissionEventKind.entries),
    missionId = stream.long(),
    ownerPlayerId = stream.string(),
    stepIndex = stream.long(),
    rallyTier = optional { stream.ordinal(RallyThresholdTier.entries) },
    releaseReason = optional { stream.ordinal(RallyReleaseReason.entries) },
    arrivedCount = stream.int(),
    effectiveCount = stream.int(),
    missingShortfallCount = stream.int(),
)

internal fun StateWriter.writeAccepted(value: ActionResult.Accepted) {
    stream.string(value.actionId)
    stream.list(value.events) { item -> writeEvent(item) }
    optional(value.queuedForStep) { item -> stream.long(item) }
}

internal fun StateReader.readAccepted(): ActionResult.Accepted = ActionResult.Accepted(
    actionId = stream.string(),
    rawEvents = stream.list { readEvent() },
    queuedForStep = optional { stream.long() },
)

internal fun StateWriter.writeRejected(value: ActionResult.Rejected) {
    stream.string(value.actionId)
    writeSimulationError(value.error)
}

internal fun StateReader.readRejected(): ActionResult.Rejected = ActionResult.Rejected(
    actionId = stream.string(),
    error = readSimulationError(),
)

internal fun StateWriter.writeProjectileObservation(value: ProjectileObservation) {
    stream.long(value.objectId)
    stream.string(value.sourceUnitId)
    optional(value.targetUnitId) { item -> stream.string(item) }
    writePosition(value.position)
    stream.double(value.heading)
    stream.double(value.remainingLife)
    writePosition(value.offset)
    stream.float(value.scatter)
    stream.double(value.height)
    stream.float(value.age)
    stream.float(value.deflectionHealth)
    stream.boolean(value.intercepted)
    optional(value.ground) { item -> writeGroundProjectileObservation(item) }
    optional(value.missile) { item -> writeMissileObservation(item) }
    optional(value.areaExpansion) { item -> writeAreaExpansionObservation(item) }
    optional(value.sourceWeaponName) { item -> stream.string(item) }
    optional(value.ballistic) { item -> writeBallisticObservation(item) }
    writeProjectileAppearance(value.appearance)
    optional(value.lightning) { item -> writeLightningSegment(item) }
    optional(value.beam) { item -> writeBeamSegment(item) }
    stream.boolean(value.alwaysVisibleInFog)
    stream.string(value.worldId)
}

internal fun StateReader.readProjectileObservation(): ProjectileObservation = ProjectileObservation(
    objectId = stream.long(),
    sourceUnitId = stream.string(),
    targetUnitId = optional { stream.string() },
    position = readPosition(),
    heading = stream.double(),
    remainingLife = stream.double(),
    offset = readPosition(),
    scatter = stream.float(),
    height = stream.double(),
    age = stream.float(),
    deflectionHealth = stream.float(),
    intercepted = stream.boolean(),
    ground = optional { readGroundProjectileObservation() },
    missile = optional { readMissileObservation() },
    areaExpansion = optional { readAreaExpansionObservation() },
    sourceWeaponName = optional { stream.string() },
    ballistic = optional { readBallisticObservation() },
    appearance = readProjectileAppearance(),
    lightning = optional { readLightningSegment() },
    beam = optional { readBeamSegment() },
    alwaysVisibleInFog = stream.boolean(),
    worldId = stream.string(),
)

internal fun StateWriter.writeEvent(value: Event) {
    stream.string(value.kind)
    optional(value.unitId) { item -> stream.string(item) }
}

internal fun StateReader.readEvent(): Event = Event(
    kind = stream.string(),
    unitId = optional { stream.string() },
)

internal fun StateWriter.writeSimulationError(value: SimulationError) {
    stream.string(value.code)
    stream.string(value.message)
}

internal fun StateReader.readSimulationError(): SimulationError = SimulationError(
    code = stream.string(),
    message = stream.string(),
)

internal fun StateWriter.writeGroundProjectileObservation(value: GroundProjectileObservation) {
    writePosition(value.targetPosition)
    stream.float(value.targetHeight)
    stream.float(value.verticalSpeed)
    optional(value.distanceSquared) { item -> stream.float(item) }
}

internal fun StateReader.readGroundProjectileObservation(): GroundProjectileObservation = GroundProjectileObservation(
    targetPosition = readPosition(),
    targetHeight = stream.float(),
    verticalSpeed = stream.float(),
    distanceSquared = optional { stream.float() },
)

internal fun StateWriter.writeMissileObservation(value: MissileObservation) {
    stream.float(value.speed)
    stream.boolean(value.reachedApex)
    stream.float(value.rawAz)
}

internal fun StateReader.readMissileObservation(): MissileObservation = MissileObservation(
    speed = stream.float(),
    reachedApex = stream.boolean(),
    rawAz = stream.float(),
)

internal fun StateWriter.writeAreaExpansionObservation(value: AreaExpansionObservation) {
    stream.float(value.remaining)
    stream.float(value.radius)
    stream.list(value.hitUnitIds) { item -> stream.string(item) }
}

internal fun StateReader.readAreaExpansionObservation(): AreaExpansionObservation = AreaExpansionObservation(
    remaining = stream.float(),
    radius = stream.float(),
    hitUnitIds = LinkedHashSet(stream.list { stream.string() }),
)

internal fun StateWriter.writeBallisticObservation(value: BallisticObservation) {
    stream.float(value.speed)
    stream.boolean(value.reachedApex)
    stream.float(value.rawAz)
}

internal fun StateReader.readBallisticObservation(): BallisticObservation = BallisticObservation(
    speed = stream.float(),
    reachedApex = stream.boolean(),
    rawAz = stream.float(),
)

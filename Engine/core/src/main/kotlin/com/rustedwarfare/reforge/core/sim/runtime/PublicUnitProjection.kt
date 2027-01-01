package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.UnitObservation

/** Only a previous neutral projection can be reused. A host DTO may contain private orders. */
internal fun UnitObservation.publicView(visibleIds: Set<String>, prior: UnitObservation?): UnitObservation {
    val relation = attachment?.takeIf { it.parentUnitId in visibleIds }
    val sub = submarine?.copy(surfaceIntent = null, verticalSpeed = null)
    val jet = amphibiousJet?.copy(flyingIntent = null, verticalSpeed = null, canDive = null)
    if (prior != null && unitId == prior.unitId && ownerPlayerId == prior.ownerPlayerId &&
        typeId == prior.typeId && position == prior.position && heading.toBits() == prior.heading.toBits() &&
        speed.toBits() == prior.speed.toBits() && angularVelocity.toBits() == prior.angularVelocity.toBits() &&
        movementState == prior.movementState && health == prior.health && maxHealth == prior.maxHealth &&
        alive == prior.alive && turretHeading.toBits() == prior.turretHeading.toBits() &&
        height.toBits() == prior.height.toBits() && constructionProgress.toBits() == prior.constructionProgress.toBits() &&
        mechPose == prior.mechPose && flightPose == prior.flightPose && waterPose == prior.waterPose &&
        hoverPose == prior.hoverPose && shield == prior.shield && sub == prior.submarine && jet == prior.amphibiousJet &&
        energy == prior.energy && nuclearDoors == prior.nuclearDoors && relation == prior.attachment &&
        diedAtStep == prior.diedAtStep && worldId == prior.worldId && visualOverrides == prior.visualOverrides &&
        modifiedStats == prior.modifiedStats && placementTags == prior.placementTags
    ) return prior

    return UnitObservation(
        unitId, ownerPlayerId, typeId, position, heading, speed, angularVelocity, null, emptyList(), movementState,
        health = health, maxHealth = maxHealth, alive = alive, turretHeading = turretHeading, height = height,
        constructionProgress = constructionProgress, mechPose = mechPose, flightPose = flightPose,
        waterPose = waterPose, hoverPose = hoverPose, shield = shield, submarine = sub, amphibiousJet = jet,
        energy = energy, nuclearDoors = nuclearDoors, attachment = relation, diedAtStep = diedAtStep,
        worldId = worldId, visualOverrides = visualOverrides, modifiedStats = modifiedStats, placementTags = placementTags,
    )
}

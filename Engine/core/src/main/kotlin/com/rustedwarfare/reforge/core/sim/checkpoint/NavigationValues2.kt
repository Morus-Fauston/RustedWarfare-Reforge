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

internal fun StateWriter.writeDepartureSource(value: PathClearanceCache.DepartureSource) {
    planning(value.map)
    writeBodyCapsule(value.shape as MovementCollisionShape.Capsule)
    stream.double(value.radius)
    stream.boolean(value.reverse)
    stream.boolean(value.canReverseAtFrom)
    writePosition(value.origin)
    writePosition(value.from)
    stream.double(value.heading)
    stream.boolean(value.leverAtFrom)
}

internal fun StateReader.readDepartureSource(): PathClearanceCache.DepartureSource = PathClearanceCache.DepartureSource(
    map = planning(),
    shape = readBodyCapsule(),
    radius = stream.double(),
    reverse = stream.boolean(),
    canReverseAtFrom = stream.boolean(),
    origin = readPosition(),
    from = readPosition(),
    heading = stream.double(),
    leverAtFrom = stream.boolean(),
)

internal fun StateWriter.writeApproach(value: PathClearanceCache.Approach) {
    planning(value.terrain)
    stream.double(value.radius)
    writePosition(value.start)
    stream.list(value.path) { item -> writePosition(item) }
}

internal fun StateReader.readApproach(): PathClearanceCache.Approach = PathClearanceCache.Approach(
    terrain = planning(),
    radius = stream.double(),
    start = readPosition(),
    path = stream.list { readPosition() },
)

internal fun StateWriter.writeMovePlanningMember(value: MovePlanningMember) {
    writeMoveAction(value.action)
    optional(value.body) { item -> writeMutableUnit(item) }
    writeMovePlanningPose(value.pose)
    writePosition(value.start)
    stream.double(value.radius)
    planning(value.terrain)
    optional(value.hull) { item -> writeHullRoute(item) }
    stream.boolean(value.hasBirthDelay)
    stream.long(value.inputPreparationNanos)
    stream.boolean(value.preferWideCorridor)
}

internal fun StateReader.readMovePlanningMember(): MovePlanningMember = MovePlanningMember(
    action = readMoveAction(),
    body = optional { readMutableUnit() },
    pose = readMovePlanningPose(),
    start = readPosition(),
    radius = stream.double(),
    terrain = planning(),
    hull = optional { readHullRoute() },
    hasBirthDelay = stream.boolean(),
    inputPreparationNanos = stream.long(),
    preferWideCorridor = stream.boolean(),
)

internal fun StateWriter.writePlannedRoute(value: PlannedRoute) {
    writePosition(value.position)
    stream.double(value.heading)
    stream.list(value.path) { item -> writePosition(item) }
}

internal fun StateReader.readPlannedRoute(): PlannedRoute = PlannedRoute(
    position = readPosition(),
    heading = stream.double(),
    path = stream.list { readPosition() },
)

internal fun StateWriter.writePathSearchCounters(value: PathSearchCounters) {
    stream.long(value.actualSearchCalls)
    stream.long(value.candidatesChecked)
    stream.long(value.popped)
    stream.long(value.expanded)
    stream.long(value.enqueued)
    stream.long(value.neighborsChecked)
    stream.long(value.heuristicCalls)
}

internal fun StateReader.readPathSearchCounters(): PathSearchCounters = PathSearchCounters(
    actualSearchCalls = stream.long(),
    candidatesChecked = stream.long(),
    popped = stream.long(),
    expanded = stream.long(),
    enqueued = stream.long(),
    neighborsChecked = stream.long(),
    heuristicCalls = stream.long(),
)

internal fun StateWriter.writeBodyCircle(value: MovementCollisionShape.Circle) {
    stream.double(value.radius)
}

internal fun StateReader.readBodyCircle(): MovementCollisionShape.Circle = MovementCollisionShape.Circle(
    radius = stream.double(),
)

internal fun StateWriter.writeBodyCapsule(value: MovementCollisionShape.Capsule) {
    stream.double(value.length)
    stream.double(value.width)
}

internal fun StateReader.readBodyCapsule(): MovementCollisionShape.Capsule = MovementCollisionShape.Capsule(
    length = stream.double(),
    width = stream.double(),
)

internal fun StateWriter.writeObstacle(value: MixedLandingBays.Obstacle) {
    stream.string(value.id)
    writePose(value.pose)
    writeMovementCollisionShape(value.shape)
}

internal fun StateReader.readObstacle(): MixedLandingBays.Obstacle = MixedLandingBays.Obstacle(
    id = stream.string(),
    pose = readPose(),
    shape = readMovementCollisionShape(),
)

internal fun StateWriter.writePose(value: MixedLandingBays.Pose) {
    writePosition(value.position)
    stream.double(value.heading)
}

internal fun StateReader.readPose(): MixedLandingBays.Pose = MixedLandingBays.Pose(
    position = readPosition(),
    heading = stream.double(),
)

internal fun StateWriter.writeHullCircle(value: HullRoute.Circle) {
    stream.double(value.radius)
    stream.double(value.boundaryRadius)
    stream.boolean(value.simplify)
    stream.boolean(value.canTurnInPlace)
    stream.double(value.minimumTurnRadius)
}

internal fun StateReader.readHullCircle(): HullRoute.Circle = HullRoute.Circle(
    radius = stream.double(),
    boundaryRadius = stream.double(),
    simplify = stream.boolean(),
    canTurnInPlace = stream.boolean(),
    minimumTurnRadius = stream.double(),
)

internal fun StateWriter.writeRectangularDeparture(value: RectangularDeparture) {
    writeBodyCapsule(value.shape as MovementCollisionShape.Capsule)
    stream.double(value.heading)
    stream.boolean(value.reverse)
    stream.boolean(value.maneuver)
    stream.boolean(value.allowsFluidLever)
    optional(value.originStart) { item -> writePosition(item) }
    stream.boolean(value.canReverse)
    stream.boolean(value.canTurnInPlace)
    stream.double(value.minimumTurnRadius)
}

internal fun StateReader.readRectangularDeparture(): RectangularDeparture = RectangularDeparture(
    shape = readBodyCapsule(),
    heading = stream.double(),
    reverse = stream.boolean(),
    maneuver = stream.boolean(),
    allowsFluidLever = stream.boolean(),
    originStart = optional { readPosition() },
    canReverse = stream.boolean(),
    canTurnInPlace = stream.boolean(),
    minimumTurnRadius = stream.double(),
)

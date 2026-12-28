package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Deep module owning [AuthorizedTerrainSpace] cache telemetry, budgeted tactical & move
 * planning, shared landing sites, knowledge replanning, connection repair, route continuation,
 * and the [UnitMovementHost] / [NavigationSubsystem] adapters (`ENG-P024-001` / `ADR-020`).
 * Never alters `core.navigation` algorithm semantics.
 */
internal class MovementPlanningCoordinator(private val context: SimulationContext) {
    internal val contacts = ModCollisionProjection(context)
    private val terrainCoordinator = AuthorizedTerrainCacheCoordinator(context)
    private val routeRepair = TacticalRouteAndConnectionRepair(context, terrainCoordinator)

    internal val planningTerrainCacheHits: Long get() = terrainCoordinator.planningTerrainCacheHits
    internal val planningTerrainCacheMisses: Long get() = terrainCoordinator.planningTerrainCacheMisses
    internal var activeStepPlanningBudget: PathWorkBudget?
        get() = routeRepair.activeStepPlanningBudget
        set(value) { routeRepair.activeStepPlanningBudget = value }
    internal var activeStepPlanningSlices: MutableList<PlanningWorkSlice>?
        get() = routeRepair.activeStepPlanningSlices
        set(value) { routeRepair.activeStepPlanningSlices = value }

    internal fun resetPlanningTerrainCacheStats() = terrainCoordinator.resetPlanningTerrainCacheStats()

    fun prewarmNavigationTerrains() = terrainCoordinator.prewarmNavigationTerrains()


    internal fun movePlanningInput(
        map: MapDefinition,
        action: MoveAction,
        repair: ManeuverRepair?,
        @Suppress("UNUSED_PARAMETER") delta: Double,
    ): MovePlanningInput {
        val collectDiagnostics = context.pathDiagnostics != null
        val unit = context.units[action.unitId]
        val members = if (unit != null && unit.alive && unit.carriedBy == null && unit.attachment == null &&
            unit.ownerPlayerId == action.actorPlayerId && unit.definition.movement.type != MovementType.NONE &&
            unit.tasks.firstOrNull()?.actionId == action.actionId &&
            (repair == null || ((unit.followsManeuverRoute ||
                repair == ManeuverRepair.CONTACT ||
                repair == ManeuverRepair.CONNECTION ||
                repair == ManeuverRepair.KNOWLEDGE) && unit.moveTarget == action.target))
        ) {
            val started = if (collectDiagnostics) System.nanoTime() else 0
            val terrain = planningTerrainFor(unit, map)
            val start = Transport.queryPosition(unit, map)
            val hull = HullRoute.forUnit(unit, map, maneuver = true)
            val preparation = if (collectDiagnostics) (System.nanoTime() - started).coerceAtLeast(0) else 0
            val body = unit.forkCopy()
            if (repair == ManeuverRepair.SHORE_REJOIN) body.updateNavigation { it.withPathPoints(unit.pathPoints.take(2)) }
            val escalateWideCorridor = repair == ManeuverRepair.CONTACT &&
                unit.terrainOnlyStall &&
                unit.repairConsecutiveFailures >= 1 &&
                (hull is RectangularDeparture && hull.shape.capRadius > minOf(map.tileWidth, map.tileHeight) * 0.5)
            listOf(
                MovePlanningMember(
                    action, body, movePlanningPose(unit), start, routeRadius(unit), terrain,
                    hull, unit.birthRemaining > 0f, preparation,
                    preferWideCorridor = escalateWideCorridor,
                ),
            )
        } else emptyList()
        val segmentPeers = mutableListOf<MovePlanningOccupant>()
        val occupants = if (members.isEmpty()) {
            emptyList()
        } else if (repair == ManeuverRepair.SHORE_REJOIN) {
            val observer = checkNotNull(members.single().body)
            val next = observer.pathPoints.getOrNull(1)
            val contactLayer = UnitContact.layer(observer)
            if (next == null || contactLayer == null) emptyList() else {
                val swept = context.spatialIndex.querySwept(
                    SpatialLayer.fromContact(contactLayer),
                    observer.position,
                    next,
                    observer.definition.movementCollision.boundingRadius,
                )
                val out = ArrayList<MovePlanningOccupant>()
                for (i in 0 until swept.size) {
                    val other = swept[i]
                    val reach = observer.definition.movementCollision.boundingRadius + other.definition.movementCollision.boundingRadius
                    if (other.unitId == observer.unitId || !UnitContact.shareLayer(observer, other) ||
                        other.position.x !in minOf(observer.position.x, next.x) - reach..maxOf(observer.position.x, next.x) + reach ||
                        other.position.y !in minOf(observer.position.y, next.y) - reach..maxOf(observer.position.y, next.y) + reach ||
                        !knowsRouteOccupant(observer, other)
                    ) continue
                    out += MovePlanningOccupant(other.forkCopy(), movePlanningPose(other), idle = other.moveTarget == null, obstructsRoute = true)
                }
                out
            }
        } else if (repair == ManeuverRepair.CONTACT) {
            val observer = checkNotNull(members.single().body)
            if (observer.landingMember?.claimed != null) {
                val layerUnits = UnitContact.layer(observer)?.let { context.spatialIndex.allInLayer(SpatialLayer.fromContact(it)) } ?: emptyList()
                val out = ArrayList<MovePlanningOccupant>()
                // CONTACT requires the saved and current hull to match before
                // checkFirstSegment. Non-turning hulls ignore moving groups
                // regardless of which group was saved in the previous slice.
                val cannotTurn = when (val hull = members.single().hull) {
                    is RectangularDeparture -> !hull.canTurnInPlace
                    is HullRoute.Circle -> !hull.canTurnInPlace
                    null -> false
                }
                for (i in 0 until layerUnits.size) {
                    val other = layerUnits[i]
                    if (other.unitId == observer.unitId || !UnitContact.shareLayer(observer, other) || !knowsRouteOccupant(observer, other)) continue
                    val peer = other.landingMember?.group === observer.landingMember?.group
                    val parkedPeer = isParkedPeer(observer, other)
                    val forceStrict = context.spatialIndex.forceStrictHardHull
                    val segment = (!peer || parkedPeer) &&
                        !(cannotTurn && other.moveTarget != null && other.landingMember != null)
                    val obstacle = parkedPeer || (!peer && other.moveTarget == null) ||
                        UnitContact.inContact(observer, other, forceStrict)
                    if (!segment && !obstacle) continue
                    val copiedOther = other.forkCopy()
                    val pose = movePlanningPose(other)
                    if (segment) {
                        segmentPeers += MovePlanningOccupant(
                            copiedOther, pose,
                            idle = other.moveTarget == null, obstructsRoute = true,
                        )
                    }
                    if (obstacle) {
                        out += MovePlanningOccupant(
                            copiedOther, pose, idle = false, obstructsRoute = true,
                            fixed = parkedPeer || !context.canDisplaceInContact(other) || !UnitContact.canPushMass(observer, other),
                        )
                    }
                }
                out
            } else {
                val contacts = routeContacts(observer)
                val out = ArrayList<MovePlanningOccupant>(contacts.size)
                for (i in 0 until contacts.size) {
                    val it = contacts[i]
                    out += MovePlanningOccupant(
                        it.forkCopy(), movePlanningPose(it), idle = false, obstructsRoute = true,
                        fixed = isParkedPeer(observer, it) || !context.canDisplaceInContact(it) || !UnitContact.canPushMass(observer, it),
                    )
                }
                out
            }
        } else {
            val observer = checkNotNull(members.single().body)
            val landing = observer.landingMember
            val targetPos = members.single().action.target
            val candidates = if (repair == null && landing != null) {
                UnitContact.layer(observer)?.let { context.spatialIndex.allInLayer(SpatialLayer.fromContact(it)) } ?: emptyList()
            } else {
                val contactLayer = UnitContact.layer(observer)
                if (contactLayer == null) emptyList() else {
                    val ownR = observer.definition.movementCollision.boundingRadius
                    context.spatialIndex.queryBounds(
                        SpatialLayer.fromContact(contactLayer),
                        targetPos.x - ownR, targetPos.x + ownR,
                        targetPos.y - ownR, targetPos.y + ownR,
                    )
                }
            }
            val out = ArrayList<MovePlanningOccupant>()
            val ownR = observer.definition.movementCollision.boundingRadius
            for (i in 0 until candidates.size) {
                val other = candidates[i]
                if (other.unitId == observer.unitId || !UnitContact.shareLayer(observer, other) ||
                    !knowsRouteOccupant(observer, other)
                ) continue
                val reach = ownR + other.definition.movementCollision.boundingRadius
                val blocksTarget = !(context.canDisplaceInContact(other) && UnitContact.canPushMass(observer, other)) &&
                    ScreenPlane.distanceSquared(targetPos, other.position) <= reach * reach
                val otherPendingMove = other.moveTarget == null &&
                    (context.currentStepState.movePlanning.pending(other.unitId) || other.unitId in context.currentStepState.pendingFlowStart)
                val otherIdle = other.moveTarget == null && !otherPendingMove
                val parkedPeer = if (repair == null && landing != null) isParkedPeer(observer, other) else false
                // MovePlanning.checkFirstSegment skips non-idle, non-fixed peers that belong to another active group;
                // pruning them here avoids O(N^2) MutableUnit.forkCopy() storms when large cohorts cross or march.
                val otherGroup = other.landingMember?.group
                val skippedByFirstSegment = !otherIdle && !blocksTarget && otherGroup != null && otherGroup !== landing?.group
                val addSegmentPeer = repair == null && landing != null &&
                    (otherGroup !== landing.group || parkedPeer) &&
                    !skippedByFirstSegment
                if (!addSegmentPeer && !blocksTarget) continue
                val copiedOther = other.forkCopy()
                val pose = movePlanningPose(other)
                if (addSegmentPeer) {
                    segmentPeers += MovePlanningOccupant(
                        copiedOther, pose,
                        idle = otherIdle, obstructsRoute = true,
                    )
                }
                if (blocksTarget) {
                    out += MovePlanningOccupant(copiedOther, pose, idle = true, obstructsRoute = true, fixed = true)
                }
            }
            out
        }
        return MovePlanningInput(map, members, occupants, collectDiagnostics, repair, segmentPeers)
    }

    internal fun movePlanningPose(unit: MutableUnit): MovePlanningPose {
        val shape = unit.definition.movementCollision
        return MovePlanningPose(
            unit.position,
            if (shape is MovementCollisionShape.Rectangle) unit.heading else 0.0,
            UnitContact.layer(unit),
            shape,
        )
    }

    internal fun publishMove(
        member: MovePlanningMember,
        repair: ManeuverRepair?,
        occupants: List<String>,
        planned: PlannedMove,
        executionStep: Long,
    ) {
        val action = member.action
        val unit = context.units.getValue(action.unitId)
        val task = checkNotNull(unit.tasks.firstOrNull())
        val route = planned.route
        if (repair == ManeuverRepair.SHORE_REJOIN) {
            if (route != null && unit.pathPoints.size > 1 && unit.pathPoints[1] == route.position &&
                unit.pathPoints.first() == member.body?.pathPoints?.firstOrNull()
            ) {
                unit.nav = unit.nav.popFrontWaypoint(maneuverTurnWaypoint = unit.position)
                unit.resetLocalProgress()
            }
            return
        }
        planned.counters?.let { counts ->
            context.pathDiagnostics?.add(
                PathSearchSample(
                    action.actionId, unit.unitId, action.atStep,
                    context.knowledgeStores != null && context.knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE,
                    if (route == null) PathSearchOutcome.UNREACHABLE else PathSearchOutcome.FOUND,
                    member.inputPreparationNanos, planned.searchNanos, counts.actualSearchCalls, counts.candidatesChecked, counts.popped, counts.expanded,
                    counts.enqueued, counts.neighborsChecked, counts.heuristicCalls, route?.path?.size ?: 0,
                    reason = repair?.reason ?: PathSearchReason.USER_MOVE, executionStep = executionStep,
                    searchTarget = route?.position ?: action.target, searchStart = member.start,
                ),
            )
        }
        if (repair != null) {
            val landing = unit.landingMember
            val lostRoute = landing?.claimed != null && (route == null || planned.nearest)
            if (landing != null && lostRoute && (
                    repair == ManeuverRepair.KNOWLEDGE ||
                        (repair == ManeuverRepair.CONTACT && unit.stalledRouteTicks >= SimulationContext.ROUTE_FAILURE_TICKS)
                    )
            ) {
                val click = landing.group.click
                val releasedContract = task.motionContract ?: MotionContract.sharedCluster(click, traversalMode = landing.group.traversalMode)
                unit.updateNavigation {
                    it.withLandingMember(LandingMember(landing.group)).bindCommandTarget(
                        target = click,
                        contract = releasedContract,
                    )
                }
                unit.taskQueue = unit.taskQueue.replaceHead(task.copy(target = click))
                unit.adoptRoute(emptyList(), click, plannedKnowledgeRevision(unit), plannedBuildingRevision(unit))
                context.currentStepState.landingOccupancy.update(unit)
                context.currentStepState.movePlanning.enqueue(
                    MoveAction(
                        task.actionId, unit.ownerPlayerId, unit.unitId, click, context.world, task.atStep,
                        cohortEscort = landing.group.traversalMode == TraversalMode.COHORT_ESCORT,
                    ),
                    selectionSize = landing.group.members.size,
                )
                context.pendingEvents += Event("group-destination-released", unit.unitId)
                return
            }
            if (repair == ManeuverRepair.CONTACT) {
                unit.updateNavigation { it.withLastManeuverContactRepair(executionStep) }
            }
            if (route != null) {
                if (planned.nearest && unit.landingMember != null && repair == ManeuverRepair.CONTACT) return
                val sameCorridorPath = route.path == unit.pathPoints || (
                    repair == ManeuverRepair.CONTACT &&
                        unit.terrainOnlyStall &&
                        route.path.size == unit.pathPoints.size &&
                        route.path.indices.all { idx ->
                            ScreenPlane.distanceSquared(route.path[idx], unit.pathPoints[idx]) <= 16.0
                        }
                    )
                if (repair == ManeuverRepair.CONTACT && sameCorridorPath) {
                    // Break repeated terrain-wedge replanning loop once wider-corridor detour & pose search
                    // still reproduce the exact same wedged polyline past the failure threshold (`ENG-P025-003`).
                    val curMap = checkNotNull(context.currentScenario).map
                    val inNarrowThroat = task.formationTargetHeading != null &&
                        FormationChokepointCoordinator.isInOrExitingNarrowThroat(unit, planningTerrainFor(unit, curMap), routeRadius(unit))
                    val stallLimit = if (inNarrowThroat) SimulationContext.ROUTE_FAILURE_TICKS * 4L else SimulationContext.ROUTE_FAILURE_TICKS
                    if (unit.terrainOnlyStall &&
                        unit.terrainCorrectionTime > 0.0 &&
                        unit.repairConsecutiveFailures >= 2 &&
                        unit.stalledRouteTicks >= stallLimit &&
                        routeContacts(unit).isEmpty()
                    ) {
                        if (task.actionId.startsWith("form-return:")) {
                            context.currentStepState.cohortMissions.formationHoldByUnit.remove(unit.unitId)
                        }
                        val isPointMarch = task.kind == UnitTaskKind.MOVE ||
                            (task.kind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)
                        if (isPointMarch && !task.factoryExit) {
                            unit.taskQueue = unit.taskQueue.pop()
                        }
                        unit.cancelRoute()
                        context.pendingEvents += Event("movement-cancelled", unit.unitId)
                        context.pendingEvents += Event("path-unreachable", unit.unitId)
                    }
                    return
                }
                if (planned.nearest) {
                    val nextNearestTarget = unit.nearestMoveTarget ?: unit.landingMember?.group?.click ?: action.target
                    val nextNearestGroup = unit.nearestMoveIsGroup || unit.landingMember != null
                    val nextMode = unit.landingMember?.group?.traversalMode
                        ?: if (action.cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
                    val nextContract = task.motionContract?.withAnchor(route.position) ?: if (unit.landingMember != null) {
                        MotionContract.sharedCluster(route.position, traversalMode = nextMode)
                    } else {
                        MotionContract.pointMove(
                            target = route.position,
                            allowShortReverse = !task.factoryExit,
                            gatheringTarget = if (task.factoryExit) null else route.position,
                            traversalMode = nextMode,
                        )
                    }
                    unit.taskQueue = unit.taskQueue.replaceHead(task.copy(target = route.position))
                    unit.updateNavigation {
                        it.bindCommandTarget(
                            target = route.position,
                            contract = nextContract,
                            followsManeuverRoute = true,
                            nearestMoveTarget = nextNearestTarget,
                            nearestMoveIsGroup = nextNearestGroup,
                        )
                    }
                }
                val curMapForAir = checkNotNull(context.currentScenario).map
                val rawPath = if (UnitLocomotion.movement(unit).type == MovementType.AIR &&
                    curMapForAir.playableZoneMask != null && !curMapForAir.playableZoneMask.isFullOpen
                ) {
                    PlayableZoneAirRouter.routeAirPath(
                        start = unit.position,
                        target = route.position,
                        radius = PlayableZoneRuntime.effectiveBoundaryRadius(unit),
                        map = curMapForAir,
                    ) ?: route.path
                } else {
                    route.path
                }
                unit.adoptRoute(
                    rawPath,
                    context.commands.logicalRouteTarget(unit, route.position),
                    plannedKnowledgeRevision(unit),
                    plannedBuildingRevision(unit),
                    occupants,
                    repairReset = !(repair == ManeuverRepair.CONTACT && unit.terrainOnlyStall),
                )
                return
            }
            if (repair == ManeuverRepair.CONTACT) return
        }
        val isActivePointMarch = task.kind == UnitTaskKind.MOVE ||
            (task.kind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)
        if (route == null) {
            if (task.actionId.startsWith("form-return:")) {
                context.currentStepState.cohortMissions.formationHoldByUnit.remove(unit.unitId)
            }
            val amphibiousPaused = repair == ManeuverRepair.CONNECTION && unit.amphibiousState != null && isActivePointMarch
            if (!amphibiousPaused && isActivePointMarch) {
                unit.taskQueue = unit.taskQueue.pop()
            }
            unit.cancelRoute()
            if (amphibiousPaused) {
                unit.amphibiousState = unit.amphibiousState?.copy(terrainPausedMove = true)
            }
            if (planned.nearest) {
                context.commands.reject(action, "immobile-unit", "No legal movement from the current pose")
                return
            }
            context.pendingEvents += Event("movement-cancelled", unit.unitId)
            context.pendingEvents += Event("path-unreachable", unit.unitId)
            return
        }
        if (isActivePointMarch && task.target != route.position) unit.taskQueue = unit.taskQueue.replaceHead(task.copy(target = route.position))
        val priorGroup = unit.landingMember?.group
        val keepSharedLandingOnNearest = planned.nearest && priorGroup != null
        val nextNearestTarget = if (planned.nearest) action.target else unit.nearestMoveTarget
        val nextNearestIsGroup = when {
            planned.nearest && !keepSharedLandingOnNearest -> unit.landingMember != null
            keepSharedLandingOnNearest -> true
            else -> unit.nearestMoveIsGroup
        }
        val nextLanding = if (planned.nearest && !keepSharedLandingOnNearest) null else unit.landingMember
        val nextManeuver = (planned.nearest || (member.hull as? RectangularDeparture)?.maneuver == true) && !member.hasBirthDelay
        val publishedMode = nextLanding?.group?.traversalMode
            ?: if (action.cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
        val publishedContract = task.motionContract?.withAnchor(route.position) ?: if (nextLanding != null &&
            UnitLocomotion.movement(unit).type != MovementType.AIR
        ) {
            MotionContract.sharedCluster(nextLanding.group.click, traversalMode = publishedMode)
        } else {
            MotionContract.pointMove(
                target = route.position,
                allowShortReverse = !task.factoryExit,
                gatheringTarget = if (task.factoryExit) null else route.position,
                traversalMode = publishedMode,
            )
        }
        unit.updateNavigation {
            it.bindCommandTarget(
                target = route.position,
                originMoveId = action.actionId,
                originAtStep = action.atStep,
                contract = publishedContract,
                followsManeuverRoute = nextManeuver,
                nearestMoveTarget = nextNearestTarget,
                nearestMoveIsGroup = nextNearestIsGroup,
                nearTargetTime = 0.0,
                landingMember = nextLanding,
            )
        }
        val curMapForAirInit = checkNotNull(context.currentScenario).map
        val initialPath = if (UnitLocomotion.movement(unit).type == MovementType.AIR &&
            curMapForAirInit.playableZoneMask != null && !curMapForAirInit.playableZoneMask.isFullOpen
        ) {
            PlayableZoneAirRouter.routeAirPath(
                start = unit.position,
                target = route.position,
                radius = PlayableZoneRuntime.effectiveBoundaryRadius(unit),
                map = curMapForAirInit,
            ) ?: route.path
        } else {
            route.path
        }
        unit.adoptRoute(
            initialPath,
            context.commands.logicalRouteTarget(unit, route.position),
            plannedKnowledgeRevision(unit),
            plannedBuildingRevision(unit),
        )
        context.pendingEvents += Event("movement-started", unit.unitId)
    }

    internal fun existingLandingSitesFor(group: GroupMoveRequest): SharedLandingSites? =
        context.currentStepState.landingSites[group]

    internal fun landingSitesFor(group: GroupMoveRequest, map: MapDefinition): SharedLandingSites? {
        val pools = context.currentStepState.landingSites
        pools[group]?.let { return it }
        val queuedGroups = context.currentStepState.queuedTaskGroups
        val members = group.trafficOrder.mapNotNull { id ->
            context.units[id]?.takeIf { u ->
                u.alive && (u.landingMember?.group === group || u.tasks.any { t -> queuedGroups[t.actionId] === group })
            }
        }
        if (members.isEmpty()) return null
        return SharedLandingSites.forGroup(map, group, members).also { pools[group] = it }
    }

    internal fun advanceSharedLandings(map: MapDefinition, budget: PathWorkBudget, slices: MutableList<PlanningWorkSlice>?) {
        val pools = context.currentStepState.landingSites
        if (budget.exhausted) {
            context.currentStepState.landingsShortOfBudget = true
            return
        }
        var anyLandingMember = false
        var anyDrivingUnclaimed = false
        for (u in context.orderedUnits()) {
            if (!u.alive) continue
            val lm = u.landingMember ?: continue
            anyLandingMember = true
            if (u.moveTarget != null && lm.claimed == null && !lm.parked) {
                anyDrivingUnclaimed = true
                break
            }
        }
        if (!anyLandingMember) {
            if (pools.isNotEmpty()) pools.clear()
            return
        }
        if (!anyDrivingUnclaimed) {
            if (pools.isNotEmpty()) {
                val activeGroups = HashSet<GroupMoveRequest>(pools.size * 2 + 2)
                for (u in context.orderedUnits()) {
                    if (u.alive) u.landingMember?.group?.let(activeGroups::add)
                }
                pools.keys.retainAll(activeGroups)
            }
            return
        }
        val groups = LinkedHashMap<GroupMoveRequest, ArrayList<MutableUnit>>()
        for (u in context.orderedUnits()) {
            if (!u.alive) continue
            val g = u.landingMember?.group ?: continue
            groups.getOrPut(g) { ArrayList() }.add(u)
        }
        pools.keys.retainAll(groups.keys)
        for ((group, members) in groups) {
            var hasDriving = false
            for (i in 0 until members.size) {
                val m = members[i]
                val lm = m.landingMember!!
                if (m.moveTarget != null && lm.claimed == null && !lm.parked) {
                    hasDriving = true
                    break
                }
            }
            if (!hasDriving) continue
            val membersDriving = members.filter { it.moveTarget != null && it.landingMember!!.claimed == null && !it.landingMember!!.parked }
            val pool = pools.getOrPut(group) { SharedLandingSites.forGroup(map, group, members) }
            val survey = pool.mixedBays ?: continue
            if (!membersDriving.any { pool.near(it.position) }) continue
            if (budget.limit - budget.used < 32) context.currentStepState.landingsShortOfBudget = true
            if (budget.exhausted) continue
            val before = budget.used
            val leader = membersDriving.first()
            val index = context.currentStepState.landingOccupancy
            fun occupied(candidateCar: MutableUnit, site: Position, arrivalHeading: Double): Boolean {
                if (index.at(site).any { id ->
                        val other = context.units[id] ?: return@any false
                        val state = other.landingMember ?: return@any false
                        other !== candidateCar && other.alive && UnitContact.shareLayer(candidateCar, other) &&
                            if (other.ownerPlayerId == candidateCar.ownerPlayerId) state.claimed == site || (state.parked && other.position == site)
                            else state.parked && other.position == site && knowsRouteOccupant(candidateCar, other)
                    }) return true
                return index.overlapsAnyActiveClaim(candidateCar, site, arrivalHeading, context.units, ::knowsRouteOccupant)
            }
            val available = budget.limit - budget.used
            val slice = PathWorkBudget(minOf(available, maxOf(1, available / 2)))
            val bays = survey.sites(planningTerrainFor(leader, map), slice)
            val decision = when {
                bays == null -> MixedLandingBays.Decision.Pending
                bays.isEmpty() -> MixedLandingBays.Decision.Ordinary
                else -> survey.choose(
                    members, bays, ::occupied, pool::near, { planningTerrainFor(it, map) },
                    context.pathPolicy, slice, pool::advanceExact,
                ) { car ->
                    val cl = UnitContact.layer(car)
                    if (cl == null) emptyList() else {
                        val layerUnits = context.spatialIndex.allInLayer(SpatialLayer.fromContact(cl))
                        val peersOut = ArrayList<MutableUnit>()
                        for (j in 0 until layerUnits.size) {
                            val other = layerUnits[j]
                            if (other !== car && other.alive && UnitContact.shareLayer(car, other) &&
                                (other.landingMember?.group !== group || isParkedPeer(car, other)) &&
                                knowsRouteOccupant(car, other)
                            ) {
                                peersOut.add(other)
                            }
                        }
                        peersOut
                    }
                }
            }
            check(budget.take(slice.used))
            if (decision is MixedLandingBays.Decision.Claim) {
                val car = decision.car
                val site = decision.path.last()
                val prev = if (decision.path.size >= 2) decision.path[decision.path.size - 2] else car.position
                val claimHeading = if (prev != site) ScreenPlane.desired(prev, site) else car.heading
                context.currentStepState.movePlanning.cancel(car.unitId)
                context.currentStepState.pendingFlowStart.remove(car.unitId)
                val headTask = car.tasks.first()
                val claimContract = headTask.motionContract ?: MotionContract.sharedCluster(site)
                car.updateNavigation {
                    it.withLandingMember(LandingMember(group, claimed = site, claimedHeading = claimHeading))
                        .bindCommandTarget(
                            target = site,
                            contract = claimContract,
                            followsManeuverRoute = true,
                        )
                }
                car.taskQueue = car.taskQueue.replaceHead(headTask.copy(target = site))
                car.adoptRoute(decision.path, site, plannedKnowledgeRevision(car), plannedBuildingRevision(car))
                index.update(car)
            }
            if (budget.used > before) {
                slices?.add(
                    PlanningWorkSlice(
                        membersDriving.map { it.unitId }, PathSearchReason.USER_MOVE,
                        budget.used - before, membersDriving.all { it.landingMember?.claimed != null }, false,
                    ),
                )
            }
        }
    }

    internal fun routeRadius(unit: MutableUnit): Double = terrainCoordinator.routeRadius(unit)

    fun authorizedNavigationTerrain(
        world: WorldHandle,
        playerId: String,
        movementType: MovementType = MovementType.LAND,
    ): AuthorizedNavigationTerrain = terrainCoordinator.authorizedNavigationTerrain(world, playerId, movementType)

    internal fun sharedFlowTerrainFor(
        ownerPlayerId: String,
        map: MapDefinition,
        movementType: MovementType,
    ): PlanningTerrain = terrainCoordinator.sharedFlowTerrainFor(ownerPlayerId, map, movementType)

    internal fun isGroundTargetBlockedForPlayer(
        playerId: String,
        movementType: MovementType,
        column: Int,
        row: Int,
    ): Boolean = terrainCoordinator.isGroundTargetBlockedForPlayer(playerId, movementType, column, row)

    @JvmName("planningTerrainFor")
    internal fun planningTerrainFor(
        unit: MutableUnit,
        map: MapDefinition,
        movementType: MovementType = UnitLocomotion.movement(unit).type,
    ): PlanningTerrain = terrainCoordinator.planningTerrainFor(unit, map, movementType)

    internal fun resolveBudgetedTacticalRoute(
        unit: MutableUnit,
        map: MapDefinition,
        actionId: String,
        atStep: Long?,
        target: Position,
        reason: PathSearchReason,
        executionStep: Long,
        start: Position = unit.position,
        targetRange: Double = 0.0,
        occupancy: RouteOccupancy? = null,
        occupantIds: List<String> = emptyList(),
        isRepair: Boolean = false,
        preservedPrefix: List<Position> = emptyList(),
        preservedSuffix: List<Position> = emptyList(),
        fallbackFullTarget: Position? = null,
        budgetOverride: PathWorkBudget? = null,
        mustCompleteInStep: Boolean = false,
        unreachablePolicy: TacticalUnreachablePolicy = TacticalUnreachablePolicy.CANCEL_ROUTE,
    ): TacticalRouteResolution = routeRepair.resolveBudgetedTacticalRoute(
        unit = unit,
        map = map,
        actionId = actionId,
        atStep = atStep,
        target = target,
        reason = reason,
        executionStep = executionStep,
        start = start,
        targetRange = targetRange,
        occupancy = occupancy,
        occupantIds = occupantIds,
        isRepair = isRepair,
        preservedPrefix = preservedPrefix,
        preservedSuffix = preservedSuffix,
        fallbackFullTarget = fallbackFullTarget,
        budgetOverride = budgetOverride,
        mustCompleteInStep = mustCompleteInStep,
        unreachablePolicy = unreachablePolicy,
    )

    internal fun plannedKnowledgeRevision(unit: MutableUnit): Long = terrainCoordinator.plannedKnowledgeRevision(unit)

    internal fun plannedBuildingRevision(unit: MutableUnit): Long = terrainCoordinator.plannedBuildingRevision(unit)

    internal fun drainCompletedRepairTacticalRoutes(map: MapDefinition, executionStep: Long) =
        routeRepair.drainCompletedRepairTacticalRoutes(map, executionStep)

    internal fun replanForKnowledge(map: MapDefinition, executionStep: Long) =
        routeRepair.replanForKnowledge(map, executionStep)

    internal fun repairInvalidConnections(map: MapDefinition, executionStep: Long) =
        routeRepair.repairInvalidConnections(map, executionStep)

    internal fun recoverStalledMoves(
        map: MapDefinition,
        step: Long,
        passageWaiting: Set<String>,
        seaDepartureWaiting: Set<String>,
        repairBudget: PathWorkBudget,
    ) = routeRepair.recoverStalledMoves(map, step, passageWaiting, seaDepartureWaiting, repairBudget)

    internal fun knowsRouteOccupant(unit: MutableUnit, other: MutableUnit): Boolean =
        !unit.ignoresContacts && !other.ignoresContacts && routeRepair.knowsRouteOccupant(unit, other)

    private fun routeContacts(unit: MutableUnit): List<MutableUnit> =
        if (unit.ignoresContacts) emptyList() else routeRepair.routeContacts(unit).filterNot { it.ignoresContacts }

    internal fun routeOccupancy(unit: MutableUnit, includeMoving: Boolean = false): RouteOccupancy? =
        if (unit.ignoresContacts) null else routeRepair.routeOccupancy(unit, includeMoving)

    internal fun prepareRouteSuccessors(map: MapDefinition, stepIndex: Long, samples: MutableList<RouteContinuationSample>?) =
        routeRepair.prepareRouteSuccessors(map, stepIndex, samples)

    internal val navigationSubsystem: NavigationSubsystem = object : NavigationSubsystem {
        override val spatialIndex: WorldSpatialIndex get() = context.spatialIndex
        override val flowFields: ChunkedFlowFieldAdapter get() = context.flowFields
        override val navigationGuidance: NavigationGuidance get() = context.flowFields
        override val landingOccupancy: LandingOccupancy get() = context.currentStepState.landingOccupancy

        override fun authorizedTerrain(unit: MutableUnit, map: MapDefinition): AuthorizedNavigationTerrain =
            this@MovementPlanningCoordinator.planningTerrainFor(unit, map)
    }

    internal val movementHost = object : UnitMovementHost {
        override val activeWorld: WorldHandle get() = context.world
        override val simulationTime: Double get() = context.simulationTime
        override val movementContract: MovementContract get() = checkNotNull(context.currentScenario?.movementContract)
        override val trafficSeparationEnabled: Boolean get() = context.trafficSeparationEnabled
        override val kinematicsConfig: KinematicsExperimentConfig get() = context.kinematicsConfig
        override val localAvoidancePolicy: LocalAvoidancePolicy? get() = context.localAvoidancePolicy
        override val units: Map<String, MutableUnit> get() = context.units
        override val spatialIndex: WorldSpatialIndex get() = contacts.index
        override val landingOccupancy: LandingOccupancy get() = context.currentStepState.landingOccupancy
        override val navigationGuidance: NavigationGuidance get() = context.flowFields
        override val buildingTerrain: DynamicBuildingGrid? get() = context.buildingTerrain
        override val pendingEvents: MutableList<Event> get() = context.pendingEvents
        override val steeringFaultHook: ((MutableUnit) -> Unit)? get() = context.steeringFaultHook

        override fun unitActionHead(unit: MutableUnit): PendingUnitAction? =
            context.matchRules.unitActionHead(unit)

        override fun terminalDesiredHeading(unit: MutableUnit): Double? =
            FormationHoldCoordinator.desiredTerminalHeading(unit, context.currentStepState)

        override fun logicalRouteTarget(unit: MutableUnit, fallback: Position): Position =
            context.commands.logicalRouteTarget(unit, fallback)

        override fun planningTerrainFor(unit: MutableUnit, map: MapDefinition): PlanningTerrain =
            this@MovementPlanningCoordinator.planningTerrainFor(unit, map)

        override fun authorizedPlanningTerrainForUnit(unitId: String): PlanningTerrain? {
            val unit = context.units[unitId] ?: return null
            val map = context.currentScenario?.map ?: return null
            return synchronized(this) {
                this@MovementPlanningCoordinator.planningTerrainFor(unit, map)
            }
        }

        override fun routeRadius(unit: MutableUnit): Double =
            this@MovementPlanningCoordinator.routeRadius(unit)

        override fun routeOccupancy(unit: MutableUnit, includeMoving: Boolean): RouteOccupancy? =
            this@MovementPlanningCoordinator.routeOccupancy(unit, includeMoving)

        override fun continuationFits(
            terrain: PlanningTerrain,
            start: Position,
            target: Position,
            heading: Double,
            hull: HullRoute?,
            radius: Double,
            occupancy: RouteOccupancy?,
        ): Boolean = routeRepair.continuationFits(terrain, start, target, heading, hull, radius, occupancy)

        override fun scheduleManeuverRepair(unit: MutableUnit, target: Position, reason: ManeuverRepair) =
            routeRepair.scheduleManeuverRepair(unit, target, reason)

        override fun landingSitesFor(group: GroupMoveRequest, map: MapDefinition): SharedLandingSites? =
            this@MovementPlanningCoordinator.landingSitesFor(group, map)

        override fun existingLandingSitesFor(group: GroupMoveRequest): SharedLandingSites? =
            this@MovementPlanningCoordinator.existingLandingSitesFor(group)

        override fun preparesRouteSuccessor(unit: MutableUnit): Boolean =
            routeRepair.preparesRouteSuccessor(unit)

        override fun onMotionArrivalCompleted(unit: MutableUnit, completedMoveId: String?) =
            context.commands.onMotionArrivalCompleted(unit, completedMoveId)

        override fun requestRouteContinuation(
            unit: MutableUnit,
            step: Long,
            estimate: Double,
            samples: MutableList<RouteContinuationSample>?,
        ): RouteContinuation = routeRepair.requestRouteContinuation(unit, step, estimate, samples)

        override fun recordRouteContinuation(
            samples: MutableList<RouteContinuationSample>?,
            step: Long,
            unit: MutableUnit,
            continuation: RouteContinuation,
            remaining: Double,
            stage: RouteContinuationStage,
        ) = routeRepair.recordRouteContinuation(samples, step, unit, continuation, remaining, stage)

        override fun knowsRouteOccupant(unit: MutableUnit, other: MutableUnit): Boolean =
            this@MovementPlanningCoordinator.knowsRouteOccupant(unit, other)

        override fun canDisplaceInContact(unit: MutableUnit): Boolean =
            context.canDisplaceInContact(unit)

        override val hasActiveFogVision: Boolean
            get() = context.currentStepState.automaticVisionSnapshots != null

        override fun isVisibleTo(playerId: String, storedPosition: Position, nativeTransportPlacement: Boolean): Boolean =
            context.matchRules.isVisibleTo(playerId, storedPosition, nativeTransportPlacement)

        override fun isParkedPeer(mover: MutableUnit, other: MutableUnit): Boolean =
            this@MovementPlanningCoordinator.isParkedPeer(mover, other)

        override fun blockAtMapBoundary(unit: MutableUnit) =
            this@MovementPlanningCoordinator.blockAtMapBoundary(unit)

        override fun approachSpeed(current: Double, target: Double, maxDelta: Double): Double =
            approach(current, target, maxDelta)

        override fun isUnitReadyForMotion(unit: MutableUnit): Boolean =
            BuildingWork.isReady(unit)

        override fun isMovementActionLocked(unit: MutableUnit): Boolean =
            CustomUnitActions.movementLocked(unit, context.matchRules.unitActionHead(unit))

        override fun isUnitIdleForSoftRelaxation(unit: MutableUnit): Boolean =
            unit.builderRuntime?.constructionWorking != true &&
                !context.currentStepState.movePlanning.pending(unit.unitId) &&
                unit.unitId !in context.currentStepState.pendingFlowStart

        override fun isNativeSeaDeparture(unit: MutableUnit): Boolean =
            FactoryExit.isNativeSeaDeparture(unit)

        override fun combatWeaponRange(unit: MutableUnit): Double? =
            UnitCombat.profile(unit)?.attackRange

        override fun recordMotionGate(unit: MutableUnit, active: Boolean) =
            Transport.recordMotionGate(unit, active)

        override fun isLoadingPairAtContact(pusher: MutableUnit, blocker: MutableUnit): Boolean =
            Transport.isLoadingPairAtContact(pusher, blocker, context.units)

        override fun limitAttachmentTurn(
            unit: MutableUnit,
            map: MapDefinition,
            headingBefore: Double,
            terrainHeading: Double,
        ): Double = UnitAttachments.limitTurn(context.units, unit, map, headingBefore, terrainHeading)

        override fun limitAttachmentTranslation(
            unit: MutableUnit,
            map: MapDefinition,
            candidate: Position,
        ): Position = UnitAttachments.limitTranslation(context.units, unit, map, candidate)

        override fun synchronizeAttachmentChildren(unit: MutableUnit) =
            UnitAttachments.synchronizeAdjustedChildren(context.units, unit, context.currentStepState).also { contacts.sync(unit) }

        override fun recordSeparationIntervention() {
            context.currentStepState.separationInterventions++
        }

        override fun recordLpSolve(used3dFallback: Boolean) {
            context.recordLpSolve(used3dFallback)
        }

        override fun consumePreSampledGuidance(
            unit: MutableUnit,
            terrain: PlanningTerrain,
            routeWaypoint: Position,
            pathSize: Int,
            executionStep: Long,
        ): NavigationGuidance.Sample? = context.consumePreSampledGuidance(
            unit = unit,
            terrain = terrain,
            routeWaypoint = routeWaypoint,
            pathSize = pathSize,
            executionStep = executionStep,
        )

        override fun consumePreEvaluatedEscortPacing(unit: MutableUnit): CohortCoordinator.EscortPacingAdvice? =
            context.consumePreEvaluatedEscortPacing(unit)

        override fun consumePreSolvedAvoidance(
            unit: MutableUnit,
            terrain: PlanningTerrain,
            movement: MovementProfile,
            desiredTarget: Position,
            baseSpeedTarget: Double,
            maximumSpeed: Double,
            finalPoint: Boolean,
            delta: Double,
            terminalDockingWeight: Double,
            ignoredContactUnitId: String?,
            engagementArcCenter: Position?,
            engagementArcRadius: Double,
            protectedClusterKey: Any?,
        ): LocomotionModule.SolveResult? = context.consumePreSolvedAvoidance(
            host = this,
            unit = unit,
            terrain = terrain,
            movement = movement,
            desiredTarget = desiredTarget,
            baseSpeedTarget = baseSpeedTarget,
            maximumSpeed = maximumSpeed,
            finalPoint = finalPoint,
            delta = delta,
            terminalDockingWeight = terminalDockingWeight,
            ignoredContactUnitId = ignoredContactUnitId,
            engagementArcCenter = engagementArcCenter,
            engagementArcRadius = engagementArcRadius,
            protectedClusterKey = protectedClusterKey,
        )
    }

    internal fun updateUnit(
        unit: MutableUnit,
        map: MapDefinition,
        delta: Double,
        executionStep: Long,
        step: CandidateStep,
        passageWaiting: Boolean,
        departureWaiting: Boolean,
    ) {
        val motion = contacts.enter(unit, step)
        try { navigationSubsystem.advanceUnit(
            host = movementHost,
            unit = unit,
            map = map,
            delta = delta,
            executionStep = executionStep,
            movePlanning = step.state.movePlanning,
            pendingFlowStart = step.state.pendingFlowStart,
            translations = motion,
            motionSamples = step.motionSamples,
            routeContinuationSamples = step.routeContinuationSamples,
            passageWaiting = passageWaiting,
            departureWaiting = departureWaiting,
        ) } finally { contacts.leave(unit) }
    }

    private fun isParkedPeer(mover: MutableUnit, other: MutableUnit): Boolean =
        other.landingMember?.let { it.parked && it.group === mover.landingMember?.group } == true


    private fun blockAtMapBoundary(unit: MutableUnit) {
        unit.speed = 0.0
        unit.flightVelocity = Position(0.0, 0.0)
        unit.angularVelocity = 0.0
        unit.cancelRoute()
        unit.movementState = MovementState.BLOCKED
        context.pendingEvents += Event("movement-boundary-blocked", unit.unitId)
    }
}

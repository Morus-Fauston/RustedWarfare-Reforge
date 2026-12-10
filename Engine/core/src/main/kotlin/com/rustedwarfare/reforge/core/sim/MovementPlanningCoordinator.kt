package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.KnowledgeException
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.navigation.*

/**
 * Deep module owning [AuthorizedTerrainSpace] cache telemetry, budgeted tactical & move
 * planning, shared landing sites, knowledge replanning, connection repair, route continuation,
 * and the [UnitMovementHost] / [NavigationSubsystem] adapters (`ENG-P024-001` / `ADR-020`).
 * Never alters `core.navigation` algorithm semantics.
 */
internal class MovementPlanningCoordinator(private val context: SimulationContext) {
    internal var planningTerrainCacheHits: Long = 0L
        private set
    internal var planningTerrainCacheMisses: Long = 0L
        private set
    internal var activeStepPlanningBudget: PathWorkBudget? = null
    internal var activeStepPlanningSlices: MutableList<PlanningWorkSlice>? = null

    internal fun resetPlanningTerrainCacheStats() {
        planningTerrainCacheHits = 0L
        planningTerrainCacheMisses = 0L
    }

    /**
     * Pre-computes immutable Chebyshev clearance & gate-throat topology masks for the active map's
     * ground/hover navigation terrains during match loading so the player's first group move does
     * not incur a one-time lazy build stall on large maps (ENG-P017-011).
     */
    fun prewarmNavigationTerrains() {
        val input = context.currentScenario ?: return
        val localPlayerId = input.players.firstOrNull { it.control == PlayerControl.LOCAL }?.playerId
            ?: input.players.firstOrNull()?.playerId
            ?: return
        for (mt in arrayOf(MovementType.LAND, MovementType.HOVER)) {
            val terrain = sharedFlowTerrainFor(localPlayerId, input.map, mt)
            terrain.clearanceField()
            terrain.gateThroatMask()
            terrain.isConnected(0, 0, 0, 0, 1)
        }
    }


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
                for (i in 0 until layerUnits.size) {
                    val other = layerUnits[i]
                    if (other.unitId == observer.unitId || !UnitContact.shareLayer(observer, other) || !knowsRouteOccupant(observer, other)) continue
                    val peer = other.landingMember?.group === observer.landingMember?.group
                    val parkedPeer = isParkedPeer(observer, other)
                    val forceStrict = context.spatialIndex.forceStrictHardHull
                    val copiedOther = if (!peer || parkedPeer || UnitContact.inContact(observer, other, forceStrict)) other.forkCopy() else null
                    if (copiedOther != null && (!peer || parkedPeer)) {
                        segmentPeers += MovePlanningOccupant(
                            copiedOther, movePlanningPose(other),
                            idle = other.moveTarget == null, obstructsRoute = true,
                        )
                    }
                    if (copiedOther != null && (parkedPeer || UnitContact.inContact(observer, other, forceStrict) ||
                            (!peer && other.moveTarget == null))
                    ) {
                        out += MovePlanningOccupant(
                            copiedOther, movePlanningPose(other), idle = false, obstructsRoute = true,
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
                if (addSegmentPeer) {
                    segmentPeers += MovePlanningOccupant(
                        copiedOther, movePlanningPose(other),
                        idle = otherIdle, obstructsRoute = true,
                    )
                }
                if (blocksTarget) {
                    out += MovePlanningOccupant(copiedOther, movePlanningPose(other), idle = true, obstructsRoute = true, fixed = true)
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
                    if (unit.terrainOnlyStall &&
                        unit.terrainCorrectionTime > 0.0 &&
                        unit.repairConsecutiveFailures >= 2 &&
                        unit.stalledRouteTicks >= SimulationContext.ROUTE_FAILURE_TICKS &&
                        routeContacts(unit).isEmpty()
                    ) {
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
                unit.adoptRoute(
                    route.path,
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
        unit.adoptRoute(
            route.path,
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

    /** Ground follows the configured source; dynamic buildings always follow owner visibility. */
    internal fun routeRadius(unit: MutableUnit): Double {
        val map = context.currentScenario?.map
        val tw = map?.tileWidth ?: 20
        val th = map?.tileHeight ?: 20
        return when (val shape = UnitLocomotion.terrainHull(unit, tw, th)) {
            is MovementCollisionShape.Rectangle -> minOf(shape.length, shape.width) / 2.0
            is MovementCollisionShape.Circle -> maxOf(shape.radius, Transport.boundaryRadius(unit))
            null -> Transport.boundaryRadius(unit)
        }
    }

    /**
     * Read-only player-knowledge-isolated navigation terrain for `(playerId, movementType)`
     * (ADR-016 / ENG-P017-004).
     */
    fun authorizedNavigationTerrain(
        world: WorldHandle,
        playerId: String,
        movementType: MovementType = MovementType.LAND,
    ): AuthorizedNavigationTerrain {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.currentScenario)
        if (input.players.none { it.playerId == playerId }) {
            throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        }
        return resolveAuthorizedTerrain(
            ownerPlayerId = playerId,
            map = input.map,
            movementType = movementType,
            escaping = false,
            overlappedBuildingCells = emptySet(),
        )
    }

    internal fun sharedFlowTerrainFor(
        ownerPlayerId: String,
        map: MapDefinition,
        movementType: MovementType,
    ): PlanningTerrain = resolveAuthorizedTerrain(
        ownerPlayerId = ownerPlayerId,
        map = map,
        movementType = movementType,
        escaping = false,
        overlappedBuildingCells = emptySet(),
    )

    /**
     * Player-authorized ground-target precheck for `Blink`, `AttachmentBlink`, and `groundLaunch` (`ADR-015`).
     * Never leaks unseen dynamic buildings or unexplored cells, while preserving full multi-layer `.tmx`
     * static overrides (`Items` / `PathingOverride`) on cells already known to [playerId].
     */
    internal fun isGroundTargetBlockedForPlayer(
        playerId: String,
        movementType: MovementType,
        column: Int,
        row: Int,
    ): Boolean {
        val baseMap = checkNotNull(context.currentScenario).map
        if (column !in 0 until baseMap.widthTiles || row !in 0 until baseMap.heightTiles) return true
        val stores = context.knowledgeStores
        if (stores == null || context.knowledgeRules?.pathSource != PathInformationSource.PLAYER_KNOWLEDGE) {
            if (context.buildingTerrain?.isBuildingCell(column, row) == true) return true
            if (movementType == MovementType.AIR || movementType == MovementType.NONE) return false
            val authMap = context.buildingTerrain?.collisionMap ?: baseMap
            return authMap.blockingFor(movementType).isBlocked(column, row)
        }
        if (context.buildingKnowledge[playerId]?.containsCell(column, row) == true) return true
        val cell = stores.getValue(playerId).snapshot(checkNotNull(context.activeWorldOrNull)).cell(column, row)
        val known = cell.visible || cell.lastKnownBlocked != null || cell.lastKnownGroundGid != null
        if (!known) return false
        if (movementType == MovementType.AIR || movementType == MovementType.NONE) return false
        return baseMap.blockingFor(movementType).isBlocked(column, row)
    }

    @JvmName("planningTerrainFor")
    internal fun planningTerrainFor(
        unit: MutableUnit,
        map: MapDefinition,
        movementType: MovementType = UnitLocomotion.movement(unit).type,
    ): PlanningTerrain {
        val ownerKnowledge = context.buildingKnowledge[unit.ownerPlayerId]
        val ownerBuildings = ownerKnowledge?.cells
        val escaping = unit.birthRemaining == 0f && ownerKnowledge != null && ownerKnowledge.containsCell(
            MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles),
            MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles),
        )
        val overlappedBuildingCells = if (unit.birthRemaining == 0f && !escaping && ownerBuildings != null && ownerBuildings.isNotEmpty()) {
            BuildingOverlapEscape.overlappedAuthorizedBuildingCells(
                unit, map, context.buildingTerrain, context.spatialIndex, context.units, ownerBuildings,
            )
        } else emptySet()
        return resolveAuthorizedTerrain(unit.ownerPlayerId, map, movementType, escaping, overlappedBuildingCells)
    }

    private fun resolveAuthorizedTerrain(
        ownerPlayerId: String,
        map: MapDefinition,
        movementType: MovementType,
        escaping: Boolean,
        overlappedBuildingCells: Set<Pair<Int, Int>>,
    ): PlanningTerrain = context.currentStepState.terrainSpace.resolve(
        activeWorld = context.world,
        ownerPlayerId = ownerPlayerId,
        map = map,
        movementType = movementType,
        escaping = escaping,
        overlappedBuildingCells = overlappedBuildingCells,
        ownerBuildings = context.buildingKnowledge[ownerPlayerId]?.cells,
        knowledgeStores = context.knowledgeStores,
        knowledgeRules = context.knowledgeRules,
        onCacheHit = { planningTerrainCacheHits++ },
        onCacheMiss = { planningTerrainCacheMisses++ },
    )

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
    ): TacticalRouteResolution {
        val samples = context.pathDiagnostics
        val collectDiagnostics = samples != null
        val prepStart = if (collectDiagnostics) System.nanoTime() else 0L
        val terrain = planningTerrainFor(unit, map)
        val queriedStart = Transport.queryPosition(unit, map, start)
        val radius = routeRadius(unit)
        val hull = HullRoute.forUnit(unit, map)
        val prepNanos = if (collectDiagnostics) (System.nanoTime() - prepStart).coerceAtLeast(0L) else 0L

        val stepBudget = activeStepPlanningBudget
        val budget = when {
            mustCompleteInStep -> PathWorkBudget(Int.MAX_VALUE)
            budgetOverride != null -> budgetOverride
            stepBudget != null -> stepBudget
            else -> PathWorkBudget(context.movePlanningBudgetPerStep)
        }
        val usedBefore = budget.used
        val slices = if (mustCompleteInStep) null else activeStepPlanningSlices
        val request = TacticalRouteRequest(
            unitId = unit.unitId,
            actionId = actionId,
            atStep = atStep,
            start = queriedStart,
            target = target,
            radius = radius,
            targetRange = targetRange,
            terrain = terrain,
            hull = hull,
            occupancy = occupancy,
            occupantIds = occupantIds,
            reason = reason,
            isRepair = isRepair,
            collectDiagnostics = collectDiagnostics,
            inputPreparationNanos = prepNanos,
            preservedPrefix = preservedPrefix,
            preservedSuffix = preservedSuffix,
            fallbackFullTarget = fallbackFullTarget,
            isCircleShape = unit.definition.movementCollision is MovementCollisionShape.Circle,
            unreachablePolicy = unreachablePolicy,
        )
        val resolution = context.currentStepState.movePlanning.resolveTactical(request, context.pathPolicy, budget, slices)
        if (mustCompleteInStep && stepBudget != null) {
            val deltaUsed = (budget.used - usedBefore).coerceAtLeast(0)
            if (deltaUsed > 0 && stepBudget.remaining > 0) {
                stepBudget.take(minOf(deltaUsed, stepBudget.remaining))
            }
        }
        if (samples != null && resolution !is TacticalRouteResolution.Pending) {
            val usedKnowledge = context.knowledgeStores != null && context.knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE
            when (resolution) {
                is TacticalRouteResolution.Ready -> {
                    val c = resolution.counters ?: PathSearchCounters()
                    val suffixPointCount = (resolution.points.size - resolution.preservedPrefixCount).coerceAtLeast(0)
                    samples += PathSearchSample(
                        actionId, unit.unitId, atStep, usedKnowledge, PathSearchOutcome.FOUND,
                        resolution.preparationNanos, resolution.searchNanos,
                        c.actualSearchCalls, c.candidatesChecked, c.popped, c.expanded, c.enqueued,
                        c.neighborsChecked, c.heuristicCalls, suffixPointCount, reason, executionStep,
                        searchTarget = target, searchStart = start,
                        preservedPrefixPointCount = resolution.preservedPrefixCount,
                    )
                }
                is TacticalRouteResolution.Unreachable -> {
                    val c = resolution.counters ?: PathSearchCounters()
                    samples += PathSearchSample(
                        actionId, unit.unitId, atStep, usedKnowledge, PathSearchOutcome.UNREACHABLE,
                        resolution.preparationNanos, resolution.searchNanos,
                        c.actualSearchCalls, c.candidatesChecked, c.popped, c.expanded, c.enqueued,
                        c.neighborsChecked, c.heuristicCalls, 0, reason, executionStep,
                        searchTarget = target, searchStart = start,
                        preservedPrefixPointCount = 0,
                    )
                }
                TacticalRouteResolution.Pending -> Unit
            }
        }
        return resolution
    }

    internal fun plannedKnowledgeRevision(unit: MutableUnit): Long =
        if (context.knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE)
            checkNotNull(context.knowledgeStores?.get(unit.ownerPlayerId)).snapshot(checkNotNull(context.activeWorldOrNull)).revision else -1L

    internal fun plannedBuildingRevision(unit: MutableUnit): Long = context.buildingKnowledge[unit.ownerPlayerId]?.revision ?: -1L

    internal fun drainCompletedRepairTacticalRoutes(map: MapDefinition, executionStep: Long) {
        val completed = context.currentStepState.movePlanning.completedRepairTacticalRequests()
        if (completed.isEmpty()) return
        for (req in completed) {
            val unit = context.units[req.unitId]
            if (unit == null || !unit.alive || unit.carriedBy != null) {
                context.currentStepState.movePlanning.cancel(req.unitId)
                continue
            }
            val currentTarget = unit.moveTarget
            if (currentTarget == null ||
                (unit.originMoveId != null && req.actionId != "repair:${unit.unitId}" && unit.originMoveId != req.actionId)
            ) {
                context.currentStepState.movePlanning.cancel(req.unitId)
                continue
            }
            val primaryRes = resolveBudgetedTacticalRoute(
                unit = unit,
                map = map,
                actionId = req.actionId,
                atStep = req.atStep,
                target = req.target,
                reason = req.reason,
                executionStep = executionStep,
                start = if (req.preservedPrefix.isNotEmpty()) req.start else unit.position,
                targetRange = req.targetRange,
                occupancy = req.occupancy,
                occupantIds = req.occupantIds,
                isRepair = true,
                preservedPrefix = req.preservedPrefix,
                preservedSuffix = req.preservedSuffix,
                fallbackFullTarget = req.fallbackFullTarget,
                unreachablePolicy = req.unreachablePolicy,
            )
            val res = if (primaryRes is TacticalRouteResolution.Unreachable && req.fallbackFullTarget != null) {
                val fallbackRange = (unit.motionContract?.goal as? MotionGoalGeometry.RangeBand)?.range ?: 0.0
                resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = req.actionId,
                    atStep = req.atStep,
                    target = req.fallbackFullTarget,
                    reason = req.reason,
                    executionStep = executionStep,
                    targetRange = fallbackRange,
                    isRepair = true,
                    unreachablePolicy = req.unreachablePolicy,
                )
            } else primaryRes
            when (res) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    if (FactoryExit.isNativeSeaDeparture(unit)) continue
                    when (req.unreachablePolicy) {
                        TacticalUnreachablePolicy.SILENT_IGNORE -> continue
                        TacticalUnreachablePolicy.STALL_MOVE_GUARDED -> {
                            if (unit.stalledRouteTicks < SimulationContext.ROUTE_FAILURE_TICKS) continue
                            val head = unit.tasks.firstOrNull()
                            val hk = head?.kind
                            if (hk == UnitTaskKind.MOVE || (hk == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)) {
                                context.currentStepState.queuedTaskGroups.remove(head.actionId)
                                unit.taskQueue = unit.taskQueue.pop()
                            }
                            unit.cancelRoute()
                            context.pendingEvents += Event("movement-cancelled", unit.unitId)
                            context.pendingEvents += Event("path-unreachable", unit.unitId)
                        }
                        TacticalUnreachablePolicy.CANCEL_ROUTE -> {
                            val head = unit.tasks.firstOrNull()
                            val hk = head?.kind
                            val isActivePointMarch = hk?.isPointMarch == true && unit.tacticalCombatTargetId == null
                            val pauseAmphibious = isActivePointMarch && unit.amphibiousState != null
                            if (hk == UnitTaskKind.BUILD) {
                                unit.pauseRoute()
                            } else {
                                unit.cancelRoute()
                                if (isActivePointMarch && !pauseAmphibious && !head.factoryExit &&
                                    (unit.tasks.size > 1 || hk == UnitTaskKind.ATTACK_MOVE)
                                ) {
                                    context.currentStepState.queuedTaskGroups.remove(head.actionId)
                                    unit.taskQueue = unit.taskQueue.pop()
                                }
                            }
                            unit.amphibiousState = unit.amphibiousState?.copy(
                                terrainPausedMove = pauseAmphibious,
                            )
                            context.pendingEvents += Event("movement-cancelled", unit.unitId)
                            context.pendingEvents += Event("path-unreachable", unit.unitId)
                        }
                    }
                }
                is TacticalRouteResolution.Ready -> {
                    unit.adoptRoute(
                        res.points,
                        context.commands.logicalRouteTarget(unit, currentTarget),
                        plannedKnowledgeRevision(unit),
                        plannedBuildingRevision(unit),
                        req.occupantIds,
                    )
                }
            }
        }
    }

    internal fun replanForKnowledge(map: MapDefinition, executionStep: Long) {
        if (context.pendingKnowledgeDiscoveries.isEmpty() && context.pendingBuildingDiscoveries.isEmpty()) return
        val mapWidth = map.widthTiles.toDouble() * map.tileWidth
        val mapHeight = map.heightTiles.toDouble() * map.tileHeight
        for (unit in context.orderedUnits()) {
            if (unit.carriedBy != null) continue
            if (UnitLocomotion.movement(unit).type == MovementType.AIR) continue
            if (unit.birthRemaining > 0f) continue
            val target = unit.moveTarget ?: continue
            val lmFlow = unit.landingMember
            if (context.trafficSeparationEnabled && lmFlow != null && lmFlow.claimed == null &&
                lmFlow.group.flowFieldEligible &&
                context.currentStepState.flowFields.activeFieldCount() > 0 &&
                context.currentStepState.flowFields.hasValidGuidanceFor(unit, planningTerrainFor(unit, map))
            ) continue
            val snapshot = context.knowledgeStores?.get(unit.ownerPlayerId)?.snapshot(context.world)
            val ground = context.pendingKnowledgeDiscoveries[unit.ownerPlayerId].orEmpty()
            val buildings = context.pendingBuildingDiscoveries[unit.ownerPlayerId].orEmpty()
            val clearanceRadius = UnitLocomotion.terrainPassabilityRadius(unit, map.tileWidth, map.tileHeight)
            val affectedGround = ground.any { (cell, discoveredAt) ->
                context.knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE &&
                    discoveredAt > unit.lastPlannedKnowledgeRevision && checkNotNull(snapshot)
                        .movementBlocked(cell.first, cell.second, UnitLocomotion.movement(unit).type, map.tileSets) &&
                    KnowledgePathImpact.affectsSegment(
                        unit.position, unit.pathPoints, target, clearanceRadius,
                        cell.first, cell.second, map.tileWidth, map.tileHeight, mapWidth, mapHeight,
                    )
            }
            val affected = affectedGround || buildings.any { (cell, discoveredAt) ->
                discoveredAt > unit.lastPlannedBuildingRevision && cell in checkNotNull(context.buildingKnowledge[unit.ownerPlayerId]).cells &&
                    KnowledgePathImpact.affectsSegment(
                        unit.position, unit.pathPoints, target, clearanceRadius,
                        cell.first, cell.second, map.tileWidth, map.tileHeight, mapWidth, mapHeight,
                    )
            }
            if (!affected) continue
            if (unit.followsManeuverRoute || unit.landingMember != null) {
                scheduleManeuverRepair(unit, target, ManeuverRepair.KNOWLEDGE)
                continue
            }
            if (unit.attackCommand != null) unit.lastAttackPathAttemptStep = executionStep
            val terrain = planningTerrainFor(unit, map)
            val oldPath = unit.pathPoints.toList()
            val prefix = mutableListOf<Position>()
            var from = unit.position
            val boundaryR = routeRadius(unit)
            for (point in oldPath) {
                if (!PlanningSegmentClearance.allows(terrain, Transport.queryPosition(unit, map, from), point, boundaryR, clearanceRadius)) break
                prefix += point
                from = point
            }
            val smallMapSync = map.widthTiles * map.heightTiles <= 16_384
            val rangeForSearch = (unit.motionContract?.goal as? MotionGoalGeometry.RangeBand)?.range ?: 0.0
            val primaryRes = if (prefix.isNotEmpty() && prefix.size < oldPath.size) {
                resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = checkNotNull(unit.originMoveId),
                    atStep = unit.originAtStep,
                    target = target,
                    reason = PathSearchReason.KNOWLEDGE_REPLAN,
                    executionStep = executionStep,
                    start = prefix.last(),
                    targetRange = rangeForSearch,
                    isRepair = true,
                    preservedPrefix = prefix,
                    mustCompleteInStep = smallMapSync,
                )
            } else null
            val finalRes = when (primaryRes) {
                is TacticalRouteResolution.Ready, TacticalRouteResolution.Pending -> primaryRes
                is TacticalRouteResolution.Unreachable, null -> resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = checkNotNull(unit.originMoveId),
                    atStep = unit.originAtStep,
                    target = target,
                    reason = PathSearchReason.KNOWLEDGE_REPLAN,
                    executionStep = executionStep,
                    start = unit.position,
                    targetRange = rangeForSearch,
                    isRepair = true,
                    mustCompleteInStep = smallMapSync,
                )
            }
            when (finalRes) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    if (FactoryExit.isNativeSeaDeparture(unit)) continue
                    if (unit.tasks.firstOrNull()?.kind == UnitTaskKind.BUILD) unit.pauseRoute()
                    else unit.cancelRoute()
                    context.pendingEvents += Event("movement-cancelled", unit.unitId)
                    context.pendingEvents += Event("path-unreachable", unit.unitId)
                }
                is TacticalRouteResolution.Ready -> {
                    unit.adoptRoute(
                        finalRes.points,
                        context.commands.logicalRouteTarget(unit, checkNotNull(unit.moveTarget)),
                        plannedKnowledgeRevision(unit),
                        plannedBuildingRevision(unit),
                    )
                }
            }
        }
    }

    internal fun repairInvalidConnections(map: MapDefinition, executionStep: Long) {
        for (unit in context.orderedUnits()) {
            if (unit.carriedBy != null) continue
            if (unit.amphibiousState?.terrainPausedMove == true && UnitLocomotion.movement(unit).type == MovementType.AIR) {
                val task = unit.tasks.firstOrNull()?.takeIf { it.kind.isPointMarch && unit.tacticalCombatTargetId == null }
                if (unit.alive && unit.moveTarget == null && task?.target != null) {
                    val resumeMode = if (task.cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
                    val resumeContract = task.motionContract ?: MotionContract.pointMove(
                        target = task.target,
                        allowShortReverse = !task.factoryExit,
                        gatheringTarget = if (task.factoryExit) null else task.target,
                        traversalMode = resumeMode,
                    )
                    unit.updateNavigation {
                        it.bindCommandTarget(
                            target = task.target,
                            originMoveId = task.actionId,
                            originAtStep = task.atStep,
                            contract = resumeContract,
                        )
                    }
                    context.commands.resumeProductionRoute(unit, map, executionStep)
                }
                unit.amphibiousState = checkNotNull(unit.amphibiousState).copy(terrainPausedMove = false)
            }
            if (UnitLocomotion.movement(unit).type == MovementType.AIR) continue
            if (unit.birthRemaining > 0f) continue
            if (FactoryExit.isNativeSeaDeparture(unit)) continue
            if (unit.ejectSaturationStreak >= 3 && FactoryExit.isFactoryDeparture(unit)) continue
            if (context.currentStepState.movePlanning.pending(unit.unitId)) continue
            val target = unit.moveTarget ?: continue
            val lmFlow = unit.landingMember
            if (context.trafficSeparationEnabled && lmFlow != null && lmFlow.claimed == null &&
                lmFlow.group.flowFieldEligible &&
                context.currentStepState.flowFields.activeFieldCount() > 0 &&
                context.currentStepState.flowFields.hasValidGuidanceFor(unit, planningTerrainFor(unit, map))
            ) continue
            val first = unit.pathPoints.firstOrNull() ?: continue
            val terrain = planningTerrainFor(unit, map)
            val start = Transport.queryPosition(unit, map)
            val radius = routeRadius(unit)
            val hull = HullRoute.forUnit(unit, map)
            val nonInPlace = !UnitLocomotion.movement(unit).canTurnInPlace
            val terrainClearance = UnitLocomotion.terrainPassabilityRadius(unit, map.tileWidth, map.tileHeight)
            val nonZeroClearance = if (nonInPlace || hull is RectangularDeparture) terrainClearance else 0.0
            fun segmentClear(a: Position, b: Position): Boolean {
                if (!PlanningSegmentClearance.allows(terrain, a, b, radius, nonZeroClearance)) return false
                if (hull is RectangularDeparture && hull.shape.capRadius > minOf(terrain.tileWidth, terrain.tileHeight) * 0.5) {
                    val grid = HullTerrainGrid.authorized(terrain)
                    val disk = CircularTerrain(hull.shape.capRadius, hull.shape.capRadius)
                    if (!disk.contains(grid, a) || disk.resolve(grid, a, b) != b) return false
                }
                return true
            }
            val firstConnectionClear = segmentClear(start, first)
            if (unit.followsManeuverRoute) {
                if (!firstConnectionClear) scheduleManeuverRepair(unit, target, ManeuverRepair.CONNECTION)
                continue
            }
            val nearCornerStall = unit.pathPoints.size > 1 &&
                ScreenPlane.distanceSquared(unit.position, first) < 9.0 &&
                !segmentClear(start, unit.pathPoints[1])
            if (firstConnectionClear && !nearCornerStall) continue
            val headTaskKind = unit.tasks.firstOrNull()?.kind
            if ((headTaskKind == UnitTaskKind.MOVE || (headTaskKind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)) &&
                unit.originMoveId != null
            ) {
                scheduleManeuverRepair(unit, target, ManeuverRepair.CONNECTION)
                continue
            }
            if (unit.attackCommand != null) unit.lastAttackPathAttemptStep = executionStep
            val rangeForSearch = (unit.motionContract?.goal as? MotionGoalGeometry.RangeBand)?.range ?: 0.0
            val oldPath = unit.pathPoints.toList()
            val tailIsClear = !nearCornerStall && rangeForSearch == 0.0 && oldPath.size > 1 && oldPath.zipWithNext().all { (a, b) ->
                segmentClear(a, b)
            }
            val repairActionId = if (context.pathDiagnostics != null) checkNotNull(unit.originMoveId) else (unit.originMoveId ?: "repair:${unit.unitId}")
            val smallMapSync = map.widthTiles * map.heightTiles <= 16_384
            val connectorRes = if (tailIsClear) {
                resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = repairActionId,
                    atStep = unit.originAtStep,
                    target = first,
                    reason = PathSearchReason.ROUTE_REPAIR,
                    executionStep = executionStep,
                    isRepair = true,
                    preservedSuffix = oldPath.drop(1),
                    fallbackFullTarget = target,
                    mustCompleteInStep = smallMapSync,
                )
            } else null
            val finalRes = when (connectorRes) {
                is TacticalRouteResolution.Ready -> connectorRes
                TacticalRouteResolution.Pending -> TacticalRouteResolution.Pending
                is TacticalRouteResolution.Unreachable, null -> resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = repairActionId,
                    atStep = unit.originAtStep,
                    target = target,
                    reason = PathSearchReason.ROUTE_REPAIR,
                    executionStep = executionStep,
                    targetRange = rangeForSearch,
                    isRepair = true,
                    mustCompleteInStep = smallMapSync,
                )
            }
            when (finalRes) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    val head = unit.tasks.firstOrNull()
                    val hk = head?.kind
                    val isActivePointMarch = hk?.isPointMarch == true && unit.tacticalCombatTargetId == null
                    val pauseAmphibious = isActivePointMarch && unit.amphibiousState != null
                    if (hk == UnitTaskKind.BUILD) {
                        unit.pauseRoute()
                    } else {
                        unit.cancelRoute()
                        if (isActivePointMarch && !pauseAmphibious && !head.factoryExit &&
                            (unit.tasks.size > 1 || hk == UnitTaskKind.ATTACK_MOVE)
                        ) {
                            context.currentStepState.queuedTaskGroups.remove(head.actionId)
                            unit.taskQueue = unit.taskQueue.pop()
                        }
                    }
                    unit.amphibiousState = unit.amphibiousState?.copy(
                        terrainPausedMove = pauseAmphibious,
                    )
                    context.pendingEvents += Event("movement-cancelled", unit.unitId)
                    context.pendingEvents += Event("path-unreachable", unit.unitId)
                }
                is TacticalRouteResolution.Ready -> {
                    unit.adoptRoute(
                        finalRes.points,
                        context.commands.logicalRouteTarget(unit, checkNotNull(unit.moveTarget)),
                        plannedKnowledgeRevision(unit),
                        plannedBuildingRevision(unit),
                    )
                }
            }
        }
    }


    internal fun recoverStalledMoves(
        map: MapDefinition,
        step: Long,
        passageWaiting: Set<String>,
        seaDepartureWaiting: Set<String>,
        repairBudget: PathWorkBudget,
    ) {
        for (unit in context.orderedUnits()) {
            val target = unit.moveTarget ?: continue
            if (!unit.alive || unit.carriedBy != null || unit.unitId in passageWaiting || unit.unitId in seaDepartureWaiting) continue
            if (unit.cohortEscortYielding) continue
            if (unit.ejectSaturationStreak >= 3 && FactoryExit.isFactoryDeparture(unit)) continue
            val stalled = unit.stalledRouteTicks
            val movingContact = unit.hardContactLimitedTicks
            val waitingForRoute = unit.landingMember?.claimed != null && unit.pathPoints.isEmpty()
            if (waitingForRoute && !context.currentStepState.movePlanning.pending(unit.unitId) && unit.landingMember!!.group.repairDue(step)) {
                scheduleManeuverRepair(unit, target, ManeuverRepair.CONTACT)
            }
            var cachedContacts: List<MutableUnit>? = null
            fun lazyContacts(): List<MutableUnit> = cachedContacts ?: routeContacts(unit).also { cachedContacts = it }
            val sustainedContact = unit.followsManeuverRoute &&
                movingContact >= ROUTE_RETRY_TICKS && lazyContacts().isNotEmpty()
            val limited = if (sustainedContact) movingContact else stalled
            val fastStallCandidate = stalled >= SimulationContext.FAST_STALL_TICKS &&
                unit.terrainCorrectionTime > 0.0 &&
                unit.terrainOnlyStall &&
                step >= unit.repairBackoffStep &&
                !context.currentStepState.movePlanning.pending(unit.unitId)
            val fastStallEligible = fastStallCandidate && lazyContacts().none { other ->
                other.moveTarget != null && other.speed > 0.05 * UnitLocomotion.movement(other).moveSpeed
            }
            val periodicRetry = limited > 0 && limited % ROUTE_RETRY_TICKS == 0L
            val retry = (periodicRetry && (!unit.terrainOnlyStall || step >= unit.repairBackoffStep)) || fastStallEligible
            val checkWall = unit.wallRepairDue(step)
            if (!retry && !checkWall) continue
            val lmFlow = unit.landingMember
            if (context.trafficSeparationEnabled && lmFlow != null && lmFlow.claimed == null &&
                lmFlow.group.flowFieldEligible &&
                context.currentStepState.flowFields.activeFieldCount() > 0 &&
                context.currentStepState.flowFields.hasValidGuidanceFor(unit, planningTerrainFor(unit, map))
            ) continue
            if ((checkWall || (stalled >= ROUTE_RETRY_TICKS || fastStallEligible) && unit.terrainCorrectionTime > 0) &&
                unit.landingMember != null && unit.definition.movementCollision is MovementCollisionShape.Circle &&
                unit.pathPoints.isNotEmpty() && repairBudget.take(1 + unit.routeOccupantIds.size)
            ) {
                val pose = unit.position
                val mid = Position(
                    (kotlin.math.floor(pose.x / map.tileWidth) + 0.5) * map.tileWidth,
                    (kotlin.math.floor(pose.y / map.tileHeight) + 0.5) * map.tileHeight,
                )
                val next = unit.pathPoints.first()
                val terrain = planningTerrainFor(unit, map)
                val hull = HullRoute.forUnit(unit, map)
                val occupancy = routeOccupancy(unit)
                fun fits(from: Position, to: Position): Boolean {
                    val tiles = kotlin.math.ceil(
                        maxOf(
                            kotlin.math.abs(to.x - from.x) / map.tileWidth,
                            kotlin.math.abs(to.y - from.y) / map.tileHeight,
                        ),
                    ).toInt()
                    return repairBudget.take(1 + tiles.coerceAtMost(SimulationContext.MOVE_PLANNING_WORK_PER_STEP) + unit.routeOccupantIds.size) &&
                        continuationFits(terrain, from, to, unit.heading, hull, routeRadius(unit), occupancy)
                }
                val bend = if (fits(pose, next)) null else {
                    val x = next.x.coerceIn(pose.x - map.tileWidth, pose.x + map.tileWidth)
                    val y = next.y.coerceIn(pose.y - map.tileHeight, pose.y + map.tileHeight)
                    listOf(mid, Position(pose.x, y), Position(x, pose.y)).firstOrNull {
                        it != pose && it != next && fits(pose, it) && fits(it, next)
                    }
                }
                if (bend != null) {
                    unit.nav = unit.nav.prependWaypoints(listOf(bend), resetLocalSegment = true)
                    unit.resetLocalProgress(clearAvoidHeading = true)
                    continue
                }
            }
            if (!retry) continue
            val nativeDeparture = FactoryExit.isNativeSeaDeparture(unit)
            val headTask = unit.tasks.firstOrNull()
            val move = headTask?.takeIf {
                it.kind == UnitTaskKind.MOVE || (it.kind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)
            }
            val workTask = headTask?.takeIf {
                it.kind == UnitTaskKind.BUILD || it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM
            }
            if (nativeDeparture && unit.birthRemaining > 0f || (!nativeDeparture && move == null && workTask == null)) continue
            if (workTask != null && !nativeDeparture) {
                val layer = UnitContact.layer(unit)
                val blockers = if (layer != null) {
                    val scanR = unit.definition.movementCollision.boundingRadius * 4.5 + 32.0
                    context.spatialIndex.queryBounds(
                        SpatialLayer.fromContact(layer),
                        unit.position.x - scanR, unit.position.x + scanR,
                        unit.position.y - scanR, unit.position.y + scanR,
                    ).filter {
                        it.unitId != unit.unitId && knowsRouteOccupant(unit, it) &&
                            (it.moveTarget == null || UnitContact.inContact(unit, it, context.spatialIndex.forceStrictHardHull))
                    }
                } else emptyList()
                val occupancy = UnitContact.routeAround(unit, blockers)
                val blockerIds = blockers.map { it.unitId }
                val workRange = unit.definition.builder?.range?.toDouble()?.let { base ->
                    val targetUnit = workTask.targetUnitId?.let { context.units[it] }
                    val bonus = if (targetUnit?.definition?.production?.exitProfile == FactoryExitProfile.NATIVE_SEA) 110.0 else 0.0
                    base + bonus
                } ?: 0.0
                val res = resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = workTask.actionId,
                    atStep = workTask.atStep,
                    target = target,
                    reason = PathSearchReason.ROUTE_REPAIR,
                    executionStep = step,
                    targetRange = workRange,
                    occupancy = occupancy,
                    occupantIds = blockerIds,
                    isRepair = true,
                    budgetOverride = repairBudget,
                    unreachablePolicy = TacticalUnreachablePolicy.SILENT_IGNORE,
                )
                if (res is TacticalRouteResolution.Ready && res.points != unit.pathPoints) {
                    unit.adoptRoute(
                        res.points,
                        context.commands.logicalRouteTarget(unit, target),
                        plannedKnowledgeRevision(unit),
                        plannedBuildingRevision(unit),
                        blockerIds,
                    )
                }
                continue
            }
            if (unit.followsManeuverRoute || !nativeDeparture && move != null) {
                if (unit.lastManeuverContactRepair != step) {
                    if (fastStallEligible || (periodicRetry && unit.terrainCorrectionTime > 0.0)) {
                        val failures = unit.repairConsecutiveFailures.coerceAtMost(2)
                        val backoff = SimulationContext.FAST_STALL_TICKS shl failures
                        unit.updateNavigation {
                            it.recordRepairBackoff(
                                backoffUntilStep = step + backoff,
                                nextConsecutiveFailures = (unit.repairConsecutiveFailures + 1).coerceAtMost(4),
                            )
                        }
                    }
                    scheduleManeuverRepair(unit, target, ManeuverRepair.CONTACT)
                }
                continue
            }
            val actionId = move?.actionId ?: checkNotNull(unit.originMoveId)
            val atStep = if (move == null) unit.originAtStep else move.atStep
            val occupants = lazyContacts()
            val occupantIds = occupants.map { it.unitId }
            val occupancy = UnitContact.routeAround(unit, occupants)
            val res = resolveBudgetedTacticalRoute(
                unit = unit,
                map = map,
                actionId = actionId,
                atStep = atStep,
                target = target,
                reason = PathSearchReason.ROUTE_REPAIR,
                executionStep = step,
                occupancy = occupancy,
                occupantIds = occupantIds,
                isRepair = true,
                budgetOverride = repairBudget,
                unreachablePolicy = TacticalUnreachablePolicy.STALL_MOVE_GUARDED,
            )
            when (res) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    if (nativeDeparture) continue
                    if (stalled < SimulationContext.ROUTE_FAILURE_TICKS) continue
                    unit.taskQueue = unit.taskQueue.pop()
                    unit.cancelRoute()
                    context.pendingEvents += Event("movement-cancelled", unit.unitId)
                    context.pendingEvents += Event("path-unreachable", unit.unitId)
                }
                is TacticalRouteResolution.Ready -> {
                    if (res.points != unit.pathPoints) {
                        unit.adoptRoute(
                            res.points,
                            context.commands.logicalRouteTarget(unit, target),
                            plannedKnowledgeRevision(unit),
                            plannedBuildingRevision(unit),
                            occupantIds,
                        )
                    }
                }
            }
        }
    }

    internal fun knowsRouteOccupant(unit: MutableUnit, other: MutableUnit): Boolean =
        other.ownerPlayerId == unit.ownerPlayerId || context.matchRules.isVisibleTo(unit.ownerPlayerId, other.position, other.nativeTransportPlacement)

    private fun routeContacts(unit: MutableUnit): List<MutableUnit> {
        val layer = UnitContact.layer(unit) ?: return emptyList()
        val r = unit.definition.movementCollision.boundingRadius + 1.0
        return context.spatialIndex.queryBounds(
            SpatialLayer.fromContact(layer),
            unit.position.x - r, unit.position.x + r,
            unit.position.y - r, unit.position.y + r,
        ).filter { it.unitId != unit.unitId && knowsRouteOccupant(unit, it) && UnitContact.inContact(unit, it, context.spatialIndex.forceStrictHardHull) }
    }

    private fun scheduleManeuverRepair(unit: MutableUnit, target: Position, reason: ManeuverRepair) {
        val original = checkNotNull(unit.originMoveId)
        val action = MoveAction(original, unit.ownerPlayerId, unit.unitId, target, context.world, unit.originAtStep)
        context.currentStepState.movePlanning.repair(action, reason)
    }

    internal fun routeOccupancy(unit: MutableUnit, includeMoving: Boolean = false): RouteOccupancy? {
        if (unit.routeOccupantIds.isEmpty()) return null
        val visible = unit.routeOccupantIds.mapNotNull { id ->
            context.units[id]?.takeIf {
                knowsRouteOccupant(unit, it) &&
                    (includeMoving || unit.definition.hardCoreCollision !is MovementCollisionShape.Circle || it.moveTarget == null)
            }
        }
        return UnitContact.routeAround(unit, visible)
    }

    internal fun prepareRouteSuccessors(map: MapDefinition, stepIndex: Long, samples: MutableList<RouteContinuationSample>?) {
        var budget = context.routePreparationBudget(stepIndex)
        val handoffDistance = checkNotNull(context.currentScenario?.movementContract).pathPointRadius
        val readyIn = 40.0
        val candidates = context.orderedUnits().mapNotNull { unit ->
            if (!preparesRouteSuccessor(unit) || unit.routeContinuation?.ready == true) return@mapNotNull null
            val movement = UnitLocomotion.movement(unit)
            val speed = UnitLocomotion.effectiveMaximumSpeed(unit, movement)
            if (speed <= 0.0) return@mapNotNull null
            val remaining = (kotlin.math.sqrt(ScreenPlane.distanceSquared(unit.position, unit.pathPoints.first())) -
                handoffDistance).coerceAtLeast(0.0)
            val remainingTicks = remaining / speed
            (unit to remainingTicks).takeIf { remainingTicks <= readyIn }
        }.sortedWith(compareBy<Pair<MutableUnit, Double>> { it.second }.thenBy { it.first.updateKey })
        for ((unit, remaining) in candidates) {
            val continuation = requestRouteContinuation(unit, stepIndex, remaining, samples)
            if (budget <= 0) continue
            budget--
            val terrain = planningTerrainFor(unit, map)
            val hull = HullRoute.forUnit(unit, map)
            val start = if (continuation.waiting) Transport.queryPosition(unit, map) else continuation.anchor
            val incoming = if (continuation.waiting) unit.heading
            else (hull as? RectangularDeparture)?.headingTowards(unit.position, start, unit.heading) ?: unit.heading
            if (continuationFits(terrain, start, continuation.successor, incoming, hull, routeRadius(unit), routeOccupancy(unit))) {
                unit.updateNavigation { it.withRouteContinuation(continuation.copy(ready = true)) }
                recordRouteContinuation(samples, stepIndex, unit, continuation, remaining, RouteContinuationStage.READY)
            }
        }
    }

    private fun requestRouteContinuation(
        unit: MutableUnit,
        step: Long,
        estimate: Double,
        samples: MutableList<RouteContinuationSample>?,
    ): RouteContinuation {
        unit.routeContinuation?.let { return it }
        val continuation = RouteContinuation(unit.pathPoints[0], unit.pathPoints[1])
        unit.updateNavigation { it.withRouteContinuation(continuation) }
        recordRouteContinuation(samples, step, unit, continuation, estimate, RouteContinuationStage.REQUESTED)
        return continuation
    }

    private fun recordRouteContinuation(
        samples: MutableList<RouteContinuationSample>?,
        step: Long,
        unit: MutableUnit,
        continuation: RouteContinuation,
        remaining: Double,
        stage: RouteContinuationStage,
    ) {
        samples?.add(
            RouteContinuationSample(
                step,
                unit.unitId,
                checkNotNull(unit.originMoveId),
                continuation.anchor,
                continuation.successor,
                remaining,
                stage,
            ),
        )
    }

    private fun continuationFits(
        terrain: PlanningTerrain,
        start: Position,
        target: Position,
        heading: Double,
        hull: HullRoute?,
        radius: Double,
        occupancy: RouteOccupancy? = null,
    ): Boolean {
        val arrival = when {
            hull == null -> {
                if (!PlanningSegmentClearance.allows(terrain, start, target, radius)) return false
                heading
            }
            hull is RectangularDeparture && !hull.canTurnInPlace -> {
                val capR = hull.shape.capRadius
                val checkR = maxOf(radius, capR)
                if (!PlanningSegmentClearance.allows(terrain, start, target, checkR, capR)) return false
                val grid = HullTerrainGrid.authorized(terrain)
                val disk = CircularTerrain(capR, capR)
                if (!disk.contains(grid, start) || disk.resolve(grid, start, target) != target) return false
                val to = hull.headingTowards(start, target, heading)
                if (capR > minOf(terrain.tileWidth, terrain.tileHeight) * 0.5) {
                    val rect = RectangularTerrain(hull.shape, to)
                    if (!rect.contains(grid, target) || !UnitContact.poseFits(hull.shape, target, to, grid)) return false
                    if (rect.contains(grid, start) && UnitContact.poseFits(hull.shape, start, to, grid) &&
                        rect.resolve(grid, start, target) != target
                    ) {
                        return false
                    }
                }
                to
            }
            else -> hull.arrival(HullTerrainGrid.authorized(terrain), start, target, heading) ?: return false
        }
        return occupancy?.allows(start, target, heading, arrival) != false
    }

    private fun preparesRouteSuccessor(unit: MutableUnit): Boolean =
        unit.alive && unit.carriedBy == null && unit.attachment == null && unit.birthRemaining == 0f &&
            !unit.followsManeuverRoute && unit.motionContract?.preparesRouteSuccessor == true && unit.pathPoints.size > 1 &&
            UnitLocomotion.movement(unit).type != MovementType.AIR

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
        override val spatialIndex: WorldSpatialIndex get() = context.spatialIndex
        override val landingOccupancy: LandingOccupancy get() = context.currentStepState.landingOccupancy
        override val navigationGuidance: NavigationGuidance get() = context.flowFields
        override val buildingTerrain: DynamicBuildingGrid? get() = context.buildingTerrain
        override val pendingEvents: MutableList<Event> get() = context.pendingEvents
        override val steeringFaultHook: ((MutableUnit) -> Unit)? get() = context.steeringFaultHook

        override fun unitActionHead(unit: MutableUnit): PendingUnitAction? =
            context.matchRules.unitActionHead(unit)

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
        ): Boolean = this@MovementPlanningCoordinator.continuationFits(terrain, start, target, heading, hull, radius, occupancy)

        override fun scheduleManeuverRepair(unit: MutableUnit, target: Position, reason: ManeuverRepair) =
            this@MovementPlanningCoordinator.scheduleManeuverRepair(unit, target, reason)

        override fun landingSitesFor(group: GroupMoveRequest, map: MapDefinition): SharedLandingSites? =
            this@MovementPlanningCoordinator.landingSitesFor(group, map)

        override fun existingLandingSitesFor(group: GroupMoveRequest): SharedLandingSites? =
            this@MovementPlanningCoordinator.existingLandingSitesFor(group)

        override fun preparesRouteSuccessor(unit: MutableUnit): Boolean =
            this@MovementPlanningCoordinator.preparesRouteSuccessor(unit)

        override fun onMotionArrivalCompleted(unit: MutableUnit, completedMoveId: String?) =
            context.commands.onMotionArrivalCompleted(unit, completedMoveId)

        override fun requestRouteContinuation(
            unit: MutableUnit,
            step: Long,
            estimate: Double,
            samples: MutableList<RouteContinuationSample>?,
        ): RouteContinuation = this@MovementPlanningCoordinator.requestRouteContinuation(unit, step, estimate, samples)

        override fun recordRouteContinuation(
            samples: MutableList<RouteContinuationSample>?,
            step: Long,
            unit: MutableUnit,
            continuation: RouteContinuation,
            remaining: Double,
            stage: RouteContinuationStage,
        ) = this@MovementPlanningCoordinator.recordRouteContinuation(samples, step, unit, continuation, remaining, stage)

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
            UnitAttachments.synchronizeAdjustedChildren(context.units, unit)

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
        navigationSubsystem.advanceUnit(
            host = movementHost,
            unit = unit,
            map = map,
            delta = delta,
            executionStep = executionStep,
            movePlanning = step.state.movePlanning,
            pendingFlowStart = step.state.pendingFlowStart,
            translations = step.translations,
            motionSamples = step.motionSamples,
            routeContinuationSamples = step.routeContinuationSamples,
            passageWaiting = passageWaiting,
            departureWaiting = departureWaiting,
        )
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

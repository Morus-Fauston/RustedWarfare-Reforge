package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.MoveAction

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import java.util.Collections


internal class MovePlanningWork(
    var input: MovePlanningInput,
    private val frontierPool: ArrayDeque<PrimitiveGridFrontier>,
    private val rectangleChecks: PathClearanceCache.RectangleChecks,
) {
    var requestKey: Any? = null
    internal var searchedResult: Map<String, PlannedMove>? = null
    internal var search: ExactPathSearch? = null
    internal var searchingNearest = false
    var localObstacles = emptyList<MovePlanningOccupant>()
    internal var checkedPeers = mutableMapOf<String, Pair<MovePlanningPose, Boolean>>()
    internal var searchNanos = 0L
    internal var checkingRoute: PlannedMove? = null
    internal var occupantIndex = -1
    internal var cache: PathClearanceCache? = PathClearanceCache(
        reuseApproach = false,
        rectangleChecks = rectangleChecks,
        sharedPool = frontierPool,
    )
    private var rollback: PathSearchRollback? = null

    fun adoptSpliced(liveInput: MovePlanningInput, spliced: Map<String, PlannedMove>) {
        input = liveInput
        searchedResult = spliced
    }

    fun checkFirstSegment(member: MovePlanningMember, end: Position, peers: List<MovePlanningOccupant>,
                          budget: PathWorkBudget): List<MovePlanningOccupant>? {
        val body = checkNotNull(member.body)
        val bodyMovement = UnitLocomotion.movement(body)
        val blocked = mutableListOf<MovePlanningOccupant>()
        for (peer in peers) {
            val peerActiveGroup = peer.body.landingMember?.group
            if (!peer.idle && !peer.fixed && peerActiveGroup != null) {
                if (peerActiveGroup !== body.landingMember?.group || !bodyMovement.canTurnInPlace) continue
            }
            val id = peer.body.unitId
            if (!UnitContact.withinSweptBounds(body, member.start, end, peer.body)) continue
            val previous = checkedPeers[id]
            val obstructs = if (previous?.first == peer.pose) previous.second else {
                if (!budget.take()) return null
                val arrivalHeading = (member.hull as? RectangularDeparture)
                    ?.headingTowards(member.start, end, body.heading) ?: body.heading
                val intersects = UnitContact.routeAround(body, listOf(peer.body))?.allows(member.start, end,
                    body.heading, arrivalHeading) == false
                checkedPeers[id] = peer.pose to intersects
                intersects
            }
            if (obstructs) blocked += peer
        }
        return blocked
    }

    fun rebind(current: MovePlanningInput): Boolean {
        if (!input.matchesRepeatedCommand(current)) return false
        input = current
        return true
    }

    fun fork(rollback: PathSearchRollback): MovePlanningWork = MovePlanningWork(input, frontierPool, rectangleChecks).also { copy ->
        copy.requestKey = requestKey
        copy.searchedResult = searchedResult
        copy.localObstacles = localObstacles
        copy.checkedPeers.putAll(checkedPeers)
        copy.search = search?.fork(rollback)
        copy.searchingNearest = searchingNearest
        copy.searchNanos = searchNanos
        copy.checkingRoute = checkingRoute
        copy.occupantIndex = occupantIndex
        copy.cache = cache?.fork()
        copy.rollback = rollback
    }

    fun stillValid(current: MovePlanningInput, result: Map<String, PlannedMove>): Boolean {
        if (!input.matches(current)) return false
        val member = current.members.singleOrNull()
        return input.repair != ManeuverRepair.CONTACT || member == null ||
            result[member.action.unitId]?.nearest != true || canStopAfterContact(member, current.occupants)
    }

    /**
     * Anti-livelock micro-nudge splice (ENG-P016-005):
     * Splices a completed circular path when the unit drifted slightly (<= 1.5 tiles) while
     * its multi-step search was in flight without discarding the whole search.
     */
    fun trySpliceMicroNudge(
        current: MovePlanningInput,
        result: Map<String, PlannedMove>,
    ): Map<String, PlannedMove>? {
        if (input.repair == ManeuverRepair.SHORE_REJOIN) return null
        if (input.map !== current.map || input.members.size != 1 || current.members.size != 1) return null
        val saved = input.members[0]
        val live = current.members[0]
        if (saved.action != live.action || saved.terrain !== live.terrain ||
            saved.radius != live.radius || saved.hasBirthDelay != live.hasBirthDelay) return null
        if (saved.pose.shape != live.pose.shape || saved.pose.layer != live.pose.layer) return null
        val liveCanTurnInPlace = live.body?.let(UnitLocomotion::movement)?.canTurnInPlace != false
        if (live.pose.shape !is MovementCollisionShape.Circle && liveCanTurnInPlace) return null
        if (live.pose.shape is MovementCollisionShape.Circle && saved.hull != live.hull) return null
        val nudgeDistSq = ScreenPlane.distanceSquared(saved.start, live.start)
        val maxNudge = minOf(input.map.tileWidth, input.map.tileHeight).toDouble() * 1.5
        if (nudgeDistSq > maxNudge * maxNudge) return null
        if (input.repair == ManeuverRepair.CONTACT) return null
        if (nudgeDistSq == 0.0) {
            if (live.pose.shape !is MovementCollisionShape.Circle) {
                return if (saved.pose == live.pose && input.matchesRouteBlockers(current)) result else null
            }
            return if (saved.pose.layer == live.pose.layer &&
                saved.pose.shape == live.pose.shape &&
                input.occupants.size == current.occupants.size &&
                input.occupants.indices.all { i ->
                    input.occupants[i].body.unitId == current.occupants[i].body.unitId &&
                        input.occupants[i].pose == current.occupants[i].pose &&
                        input.occupants[i].idle == current.occupants[i].idle &&
                        input.occupants[i].obstructsRoute == current.occupants[i].obstructsRoute &&
                        input.occupants[i].fixed == current.occupants[i].fixed
                }
            ) result else null
        }
        val savedBlockers = input.occupants.filter { it.obstructsRoute }.map { it.body.unitId }
        val liveBlockers = current.occupants.filter { it.obstructsRoute }.map { it.body.unitId }
        if (savedBlockers != liveBlockers) return null
        val planned = result[live.action.unitId] ?: return null
        val route = planned.route ?: return null
        if (route.path.isEmpty()) return null
        val first = route.path.first()
        val liveOccupancy = live.body?.let { body ->
            UnitContact.routeAround(body, current.occupants.filter { it.obstructsRoute }.map { it.body })
        }
        fun legClear(from: Position, to: Position): Boolean {
            val hull = live.hull
            if (hull is RectangularDeparture && !hull.canTurnInPlace) {
                val halfW = minOf(hull.shape.length, hull.shape.width) * 0.5
                if (!PlanningSegmentClearance.allows(live.terrain, from, to, halfW, halfW + 1.2)) return false
                return liveOccupancy?.allows(from, to, live.pose.heading, live.pose.heading) != false
            }
            if (!PlanningSegmentClearance.allows(live.terrain, from, to, live.radius)) {
                return false
            }
            if (hull != null && hull.arrival(HullTerrainGrid.authorized(live.terrain), from, to, live.pose.heading) == null) {
                return false
            }
            return liveOccupancy?.allows(from, to, live.pose.heading, live.pose.heading) != false
        }
        val splicedPath = when {
            legClear(live.start, first) -> route.path
            route.path.size > 1 && legClear(live.start, route.path[1]) -> route.path.drop(1)
            else -> {
                val mid = Position(
                    (kotlin.math.floor(live.start.x / input.map.tileWidth) + 0.5) * input.map.tileWidth,
                    (kotlin.math.floor(live.start.y / input.map.tileHeight) + 0.5) * input.map.tileHeight,
                )
                val bend = listOf(mid, saved.start).firstOrNull { p ->
                    p != live.start && p != first && legClear(live.start, p) && legClear(p, first)
                } ?: return null
                listOf(bend) + route.path
            }
        }
        val updatedRoute = route.copy(path = splicedPath)
        return mapOf(live.action.unitId to planned.copy(route = updatedRoute))
    }

    private fun checkShoreSuccessor(member: MovePlanningMember, budget: PathWorkBudget): Map<String, PlannedMove>? {
        val body = checkNotNull(member.body)
        val next = body.pathPoints.getOrNull(1) ?: return emptyMap()
        val hull = member.hull as? RectangularDeparture ?: return emptyMap()
        if (occupantIndex < 0) {
            if (!budget.take()) return null
            val heading = hull.arrival(HullTerrainGrid.authorized(member.terrain), member.start, next, member.pose.heading)
                ?: return emptyMap()
            checkingRoute = PlannedMove(PlannedRoute(next, heading, listOf(next)), null, 0)
            occupantIndex = 0
        }
        val accepted = checkNotNull(checkingRoute)
        val heading = checkNotNull(accepted.route).heading
        while (occupantIndex < input.occupants.size) {
            if (!budget.take()) return null
            val obstacle = input.occupants[occupantIndex++].body
            if (UnitContact.routeAround(body, listOf(obstacle))?.allows(member.start, next, member.pose.heading, heading) == false)
                return emptyMap()
        }
        return mapOf(member.action.unitId to accepted)
    }

    fun advance(pathPolicy: ClearanceAStarPolicy, budget: PathWorkBudget): Map<String, PlannedMove>? {
        searchedResult?.let { return it }
        val member = input.members.singleOrNull() ?: return emptyMap()
        if (input.repair == ManeuverRepair.SHORE_REJOIN) return checkShoreSuccessor(member, budget)?.also { searchedResult = it }
        val point = member.action.target
        val attempt = if (member.hasBirthDelay) {
            if (!budget.take()) return null
            birthRoute(member, point)
        } else planRoute(member, point, pathPolicy, budget) ?: return null
        return mapOf(member.action.unitId to attempt).also { searchedResult = it }
    }

    private fun birthRoute(member: MovePlanningMember, point: Position): PlannedMove {
        val map = input.map
        val fits = MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth,
            map.heightTiles.toDouble() * map.tileHeight, point, member.radius)
        return PlannedMove(if (fits) routeFor(member, point, listOf(point)) else null, null, 0)
    }

    private fun planRoute(member: MovePlanningMember, point: Position, policy: ClearanceAStarPolicy,
                          budget: PathWorkBudget, clearApproach: Boolean = false): PlannedMove? {
        val active = search ?: run {
            val occupancy = if (clearApproach) null else member.body?.let { body ->
                UnitContact.routeAround(body, (input.occupants.filter { it.obstructsRoute } + localObstacles).map { it.body })
            }
            val counters = if (input.collectDiagnostics) PathSearchCounters() else null
            val started = if (searchingNearest) policy.beginNearest(member.terrain, member.start, point, member.radius,
                member.hull, occupancy, counters) else policy.beginExact(member.terrain, member.start, point, member.radius,
                member.hull, occupancy, counters, preferWideCorridor = member.preferWideCorridor)
            (rollback?.let { started.fork(it) } ?: started).also { search = it }
        }
        val startTime = if (input.collectDiagnostics) System.nanoTime() else 0
        active.advance(budget, cache)
        if (input.collectDiagnostics) searchNanos += (System.nanoTime() - startTime).coerceAtLeast(0)
        if (!active.finished) return null
        if (active.path == null && input.repair == ManeuverRepair.CONTACT && canStopAfterContact(member, input.occupants)) {
            val result = PlannedMove(routeFor(member, member.start, listOf(member.start)), active.counters, searchNanos, nearest = true)
            search = null
            searchingNearest = false
            searchNanos = 0L
            return result
        }
        val stationaryPath = active.path?.all { it == member.start } == true
        val ordinaryRepairWithoutManeuver = (input.repair == ManeuverRepair.KNOWLEDGE || input.repair == ManeuverRepair.CONNECTION) &&
            member.body != null && !member.body.followsManeuverRoute &&
            member.body.landingMember == null
        val closedIslandFogUnreachable = active.path == null &&
            member.terrain.isClosedKnownIslandToFogPosition(member.start, point)
        val crossWaterDisconnected = active.path == null &&
            isCrossWaterDisconnected(input.map, member.terrain, member, point)
        val escalatedTerrainContact = input.repair == ManeuverRepair.CONTACT && member.preferWideCorridor && active.path == null
        if ((active.path == null || stationaryPath) && !searchingNearest &&
            !closedIslandFogUnreachable &&
            !crossWaterDisconnected &&
            !ordinaryRepairWithoutManeuver &&
            (input.repair != ManeuverRepair.CONTACT || escalatedTerrainContact)) {
            searchingNearest = true
            search = null
            return null
        }
        val planned = active.path?.let { routeFor(member, if (searchingNearest) it.last() else point, it) }
        val result = PlannedMove(planned, active.counters, searchNanos, nearest = searchingNearest)
        search = null
        searchingNearest = false
        searchNanos = 0
        return result
    }

    private fun canStopAfterContact(member: MovePlanningMember, occupants: List<MovePlanningOccupant>): Boolean {
        val unit = member.body ?: return false
        if (unit.stalledRouteTicks < 420L) return false
        val blockers = occupants.filter { it.obstructsRoute }
        if (blockers.isEmpty()) return false
        if (unit.landingMember != null)
            return blockers.any { it.fixed && it.body.moveTarget == null }
        return blockers.all {
            it.fixed && it.body.moveTarget == null || opposingBlockedMoves(unit, it.body)
        }
    }

    private fun opposingBlockedMoves(unit: MutableUnit, other: MutableUnit): Boolean {
        if (other.ownerPlayerId != unit.ownerPlayerId || other.landingMember != null ||
            other.stalledRouteTicks < 420L) return false
        fun blockedBy(driver: MutableUnit, blocker: MutableUnit): Boolean {
            val pointGoal = driver.motionContract?.goal as? MotionGoalGeometry.Point
            if (pointGoal == null || driver.moveTarget == null || pointGoal.anchor != driver.moveTarget) return false
            val first = driver.pathPoints.firstOrNull() ?: return false
            val aim = if (first == driver.position) driver.pathPoints.getOrNull(1) ?: return false else first
            return UnitContact.routeAround(driver, listOf(blocker))
                ?.allows(driver.position, aim, driver.heading, driver.heading) == false
        }
        return blockedBy(unit, other) && blockedBy(other, unit)
    }

    private fun routeFor(member: MovePlanningMember, point: Position, path: List<Position>): PlannedRoute {
        val body = member.body ?: return PlannedRoute(point, member.pose.heading, path)
        val shape = body.definition.movementCollision
        if (shape !is MovementCollisionShape.Rectangle) return PlannedRoute(point, body.heading, path)
        var from = body.position
        var heading = body.heading
        for (waypoint in path) {
            if (from != waypoint) heading = ScreenPlane.desired(from, waypoint)
            from = waypoint
        }
        return PlannedRoute(point, heading, path)
    }

    private fun isCrossWaterDisconnected(
        map: MapDefinition,
        terrain: PlanningTerrain,
        member: MovePlanningMember,
        point: Position,
    ): Boolean {
        val body = member.body ?: return false
        val moveType = UnitLocomotion.movement(body).type
        if (moveType != MovementType.LAND && moveType != MovementType.OVER_CLIFF) return false
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        val sc = kotlin.math.floor(member.start.x / terrain.tileWidth).toInt().coerceIn(0, w - 1)
        val sr = kotlin.math.floor(member.start.y / terrain.tileHeight).toInt().coerceIn(0, h - 1)
        val gc = kotlin.math.floor(point.x / terrain.tileWidth).toInt().coerceIn(0, w - 1)
        val gr = kotlin.math.floor(point.y / terrain.tileHeight).toInt().coerceIn(0, h - 1)
        if (terrain.isUnknownCell(gc, gr)) return false
        var startComp = terrain.componentId(sc, sr, 1)
        if (startComp == 0) {
            outer@ for (dy in -1..1) {
                val nr = sr + dy
                if (nr !in 0 until h) continue
                for (dx in -1..1) {
                    val nc = sc + dx
                    if (nc !in 0 until w) continue
                    val c = terrain.componentId(nc, nr, 1)
                    if (c != 0) {
                        startComp = c
                        break@outer
                    }
                }
            }
        }
        if (startComp == 0) return false
        val goalComp = terrain.componentId(gc, gr, 1)
        if (goalComp == 0 || goalComp == startComp) return false
        for (dy in -2..2) {
            val nr = gr + dy
            if (nr !in 0 until h) continue
            for (dx in -2..2) {
                val nc = gc + dx
                if (nc !in 0 until w) continue
                if (terrain.componentId(nc, nr, 1) == startComp) return false
            }
        }
        val steps = maxOf(kotlin.math.abs(gc - sc), kotlin.math.abs(gr - sr))
        if (steps <= 0) return false
        val baseW = map.widthTiles
        val baseH = map.heightTiles
        var knownWaterCells = 0
        for (i in 1..steps) {
            val c = sc + ((gc - sc) * i) / steps
            val r = sr + ((gr - sr) * i) / steps
            if (!terrain.isUnknownCell(c, r) && terrain.isBlocked(c, r)) {
                val baseC = ((c.toLong() * baseW) / w).toInt().coerceIn(0, baseW - 1)
                val baseR = ((r.toLong() * baseH) / h).toInt().coerceIn(0, baseH - 1)
                if (map.isLiquid(baseC, baseR)) {
                    knownWaterCells++
                    if (knownWaterCells >= 2) return true
                }
            }
        }
        return false
    }
}

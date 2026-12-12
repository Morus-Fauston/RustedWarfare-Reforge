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

internal data class MovePlanningPose(val position: Position, val heading: Double, val layer: ContactLayer?,
                                     val shape: MovementCollisionShape)

internal data class MovePlanningMember(
    val action: MoveAction,
    val body: MutableUnit?,
    val pose: MovePlanningPose,
    val start: Position,
    val radius: Double,
    val terrain: PlanningTerrain,
    val hull: HullRoute?,
    val hasBirthDelay: Boolean,
    val inputPreparationNanos: Long,
    val preferWideCorridor: Boolean = false,
)

internal data class PlannedRoute(val position: Position, val heading: Double, val path: List<Position>)

internal data class MovePlanningOccupant(
    val body: MutableUnit,
    val pose: MovePlanningPose,
    val idle: Boolean,
    val obstructsRoute: Boolean = false,
    val fixed: Boolean = false,
)

internal enum class ManeuverRepair(val reason: PathSearchReason) {
    SHORE_REJOIN(PathSearchReason.ROUTE_REPAIR),
    CONTACT(PathSearchReason.ROUTE_REPAIR),
    CONNECTION(PathSearchReason.ROUTE_REPAIR),
    KNOWLEDGE(PathSearchReason.KNOWLEDGE_REPLAN),
}

internal data class MovePlanningInput(
    val map: MapDefinition,
    val members: List<MovePlanningMember>,
    val occupants: List<MovePlanningOccupant>,
    val collectDiagnostics: Boolean,
    val repair: ManeuverRepair? = null,
    val segmentPeers: List<MovePlanningOccupant> = emptyList(),
) {
    fun matches(current: MovePlanningInput): Boolean =
        matchesMembers(current) && sameOccupants(occupants, current.occupants)

    fun matchesMembers(current: MovePlanningInput): Boolean =
        matchesMembers(current, replacingCommand = false)

    fun matchesRepeatedCommand(current: MovePlanningInput): Boolean =
        collectDiagnostics == current.collectDiagnostics && repair == null && current.repair == null &&
            matchesMembers(current, replacingCommand = true) && sameOccupants(occupants, current.occupants)

    private fun matchesMembers(current: MovePlanningInput, replacingCommand: Boolean): Boolean =
        map === current.map && members.size == current.members.size &&
            members.indices.all { index ->
                val saved = members[index]
                val next = current.members[index]
                (if (replacingCommand) saved.action.sameMoveRequest(next.action) &&
                    saved.body?.landingMember?.group.sameGroupTarget(next.body?.landingMember?.group) else saved.action == next.action) &&
                    saved.pose == next.pose && saved.start == next.start &&
                    saved.radius == next.radius && saved.terrain === next.terrain && saved.hull == next.hull &&
                    saved.hasBirthDelay == next.hasBirthDelay && saved.preferWideCorridor == next.preferWideCorridor
            }

    fun matchesRouteBlockers(current: MovePlanningInput): Boolean =
        sameOccupants(occupants.filter { it.obstructsRoute }, current.occupants.filter { it.obstructsRoute })

    private fun sameOccupants(previous: List<MovePlanningOccupant>, current: List<MovePlanningOccupant>): Boolean =
        previous.size == current.size && previous.indices.all { index ->
            val saved = previous[index]
            val next = current[index]
            saved.body.unitId == next.body.unitId && saved.pose == next.pose &&
                saved.idle == next.idle && saved.obstructsRoute == next.obstructsRoute && saved.fixed == next.fixed
        }
}

internal fun MoveAction.sameMoveRequest(other: MoveAction): Boolean =
    unitId == other.unitId && actorPlayerId == other.actorPlayerId && world === other.world && target == other.target &&
        cohortEscort == other.cohortEscort

internal fun GroupMoveRequest?.sameGroupTarget(other: GroupMoveRequest?): Boolean =
    (this == null && other == null) ||
        (this != null && other != null && world === other.world && actor == other.actor &&
            click == other.click && members == other.members && traversalMode == other.traversalMode)

internal data class PlannedMove(val route: PlannedRoute?, val counters: PathSearchCounters?, val searchNanos: Long,
                                val nearest: Boolean = false)

internal enum class TacticalUnreachablePolicy {
    CANCEL_ROUTE,
    SILENT_IGNORE,
    STALL_MOVE_GUARDED,
}

internal data class TacticalRouteRequest(
    val unitId: String,
    val actionId: String,
    val atStep: Long?,
    val start: Position,
    val target: Position,
    val radius: Double,
    val targetRange: Double,
    val terrain: PlanningTerrain,
    val hull: HullRoute?,
    val occupancy: RouteOccupancy? = null,
    val occupantIds: List<String> = emptyList(),
    val reason: PathSearchReason,
    val isRepair: Boolean = false,
    val collectDiagnostics: Boolean = false,
    val inputPreparationNanos: Long = 0L,
    val preservedPrefix: List<Position> = emptyList(),
    val preservedSuffix: List<Position> = emptyList(),
    val fallbackFullTarget: Position? = null,
    val isCircleShape: Boolean = true,
    val unreachablePolicy: TacticalUnreachablePolicy = TacticalUnreachablePolicy.CANCEL_ROUTE,
)

internal sealed interface TacticalRouteResolution {
    data class Ready(
        val points: List<Position>,
        val counters: PathSearchCounters?,
        val preparationNanos: Long,
        val searchNanos: Long,
        val preservedPrefixCount: Int,
    ) : TacticalRouteResolution

    data class Unreachable(
        val counters: PathSearchCounters?,
        val preparationNanos: Long,
        val searchNanos: Long,
    ) : TacticalRouteResolution

    data object Pending : TacticalRouteResolution
}


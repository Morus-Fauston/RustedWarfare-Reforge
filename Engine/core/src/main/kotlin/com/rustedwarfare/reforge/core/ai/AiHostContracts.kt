package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.AiUnitIntrospection
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import com.rustedwarfare.reforge.core.sim.Action
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.WorldHandle
import java.util.Collections
import kotlin.random.Random

/**
 * Read-only summary of a participant seat's team relation and control mode.
 */
data class AiSeatSummary(
    val playerId: String,
    val teamId: String?,
    val control: PlayerControl,
)

/**
 * Read-only match rule and static grid summary supplied once at match start.
 */
data class AiMatchRulesSummary(
    val winMode: MatchWinMode,
    val noNukes: Boolean,
    val incomeMultiplier: Float,
    val startingCredits: Long,
    val mapWidthTiles: Int,
    val mapHeightTiles: Int,
    val tileWidth: Int,
    val tileHeight: Int,
) {
    val nukesEnabled: Boolean get() = !noNukes
}

/**
 * Read-only match-scoped context injected into [AiController.onMatchStart].
 *
 * Exposes static content definitions, unit introspections, deterministic per-seat [Random],
 * static initial spawn anchor coordinates, seat team relations, match rule parameters, and
 * fog-filtered [AuthorizedNavigationTerrain] topology queries without ever exposing
 * `SimulationContext` or `MapDefinition`.
 */
class AiMatchContext internal constructor(
    val playerId: String,
    val teamId: String?,
    seats: List<AiSeatSummary>,
    initialSpawnPointsByPlayer: Map<String, List<Position>>,
    unitDefinitions: Map<String, UnitDefinition>,
    unitIntrospections: Map<String, AiUnitIntrospection>,
    val random: Random,
    val rules: AiMatchRulesSummary,
    private val navigationTerrainLookup: (MovementType) -> AuthorizedNavigationTerrain,
) {
    val seats: List<AiSeatSummary> = Collections.unmodifiableList(ArrayList(seats))
    val initialSpawnPointsByPlayer: Map<String, List<Position>> = Collections.unmodifiableMap(
        LinkedHashMap<String, List<Position>>(initialSpawnPointsByPlayer.size).apply {
            for ((pid, anchors) in initialSpawnPointsByPlayer) {
                put(pid, Collections.unmodifiableList(ArrayList(anchors)))
            }
        },
    )
    val unitDefinitions: Map<String, UnitDefinition> = Collections.unmodifiableMap(LinkedHashMap(unitDefinitions))
    val unitIntrospections: Map<String, AiUnitIntrospection> = Collections.unmodifiableMap(LinkedHashMap(unitIntrospections))

    private val seatsByPlayerId: Map<String, AiSeatSummary> = this.seats.associateBy { it.playerId }

    /** True when [otherPlayerId] is [playerId] or shares a non-blank, non-neutral team with [playerId]. */
    fun areAllies(otherPlayerId: String): Boolean {
        if (otherPlayerId == playerId) return true
        val selfTeam = teamId?.takeIf { it.isNotBlank() && !it.equals("neutral", ignoreCase = true) } ?: return false
        val otherSeat = seatsByPlayerId[otherPlayerId] ?: return false
        return selfTeam == otherSeat.teamId
    }

    /** True when [otherPlayerId] is an active non-neutral participant seat hostile to [playerId]. */
    fun isHostile(otherPlayerId: String): Boolean {
        if (otherPlayerId == playerId) return false
        if (otherPlayerId !in seatsByPlayerId) return false
        return !areAllies(otherPlayerId)
    }

    /**
     * Returns the fog-isolated [AuthorizedNavigationTerrain] view for [playerId] and [movementType],
     * providing O(1) connected-component (`componentId`, `isConnected`), clearance-ring, and
     * choke-point (`isGateThroat`) topology queries without leaking unseen map truth.
     */
    fun navigationTerrain(movementType: MovementType = MovementType.LAND): AuthorizedNavigationTerrain =
        navigationTerrainLookup(movementType)
}

/**
 * Narrow command submission capability scoped to a single [PlayerControl.AI] seat.
 * Never exposes `SimulationContext` or `MapDefinition`.
 */
interface AiCommandSink : AiCohortOrders {
    val world: WorldHandle
    val playerId: String

    fun nextActionId(prefix: String = "ai"): String

    fun submit(action: Action): ActionResult

    /**
     * Submits a coordinated group move for [unitIds] owned by [playerId], reusing shared flow-field
     * routing and side-by-side landing claims when 2 or more eligible mobile units participate.
     */
    fun submitGroupMove(
        unitIds: Collection<String>,
        target: Position,
        cohortEscort: Boolean = false,
        append: Boolean = false,
    ): List<ActionResult>

    /**
     * Submits a coordinated group attack-move for [unitIds] owned by [playerId], reusing shared
     * flow-field routing and side-by-side landing claims when 2 or more eligible mobile units participate.
     */
    fun submitGroupAttackMove(
        unitIds: Collection<String>,
        target: Position,
        cohortEscort: Boolean = false,
        append: Boolean = false,
    ): List<ActionResult>
}

/**
 * Optional per-unit-type skill hook for deciding when an individual unit triggers custom unit
 * actions using strictly fog-filtered lightweight [PlayerObservation] (purely visual UI fields
 * such as `projectiles`, `projectileEvents`, `weapons`, and animation `*Pose` records are omitted
 * per `ADR-022`).
 */
fun interface UnitSkillPolicy {
    fun decideAction(observation: PlayerObservation, unit: UnitObservation, sink: AiCommandSink)
}

/**
 * Pluggable seat-level AI controller consuming strictly fog-filtered lightweight [PlayerObservation]
 * and submitting ordinary authorized commands through [AiCommandSink].
 */
interface AiController {
    val id: String

    fun onMatchStart(context: AiMatchContext) = Unit

    /**
     * Fast zero-observation step gate consulted before materializing [PlayerObservation] for [stepIndex].
     * Returning `false` skips observation construction and [onStep] on non-decision simulation steps.
     */
    fun shouldRun(stepIndex: Long): Boolean = true

    /**
     * Seat-level decision callback. Purely visual UI payloads (`projectiles`, `projectileEvents`,
     * `weapons`, `mechPose`, `waterPose`, `hoverPose`, `flightPose`) are omitted in the lightweight
     * AI view per `ADR-022`; rely on authoritative gameplay fields (`units`, `unitDefinitions`,
     * `authorizedTerrain`, `factoryQueues`, `upgradeQueues`, `credits`, `events`, `actionResults`).
     */
    fun onStep(observation: PlayerObservation, sink: AiCommandSink)

    fun onMatchEnd() = Unit
}

/**
 * Zero-logic passive controller backing `IDLE` sandbox dummy seats and unconfigured AI slots.
 */
object NoOpAiController : AiController {
    override val id: String = "noop"

    override fun shouldRun(stepIndex: Long): Boolean = false

    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
}

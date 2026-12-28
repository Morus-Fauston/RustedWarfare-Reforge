package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.isDeployableBuildingForm
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.navigation.MotionContract
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.units.*

data class Position(val x: Double, val y: Double)

data class CoordinateModel(
    val id: String,
    val space: String,
    val xAxis: String,
    val yAxis: String,
    val origin: String,
    val unit: String,
    val valueType: String,
    val precision: String,
)

data class TimeModel(val id: String, val deltaUnit: String, val precision: String, val stepRule: String)

enum class PlayerControl {
    LOCAL,
    NONE,
    AI,
    ;

    val isCommandCapable: Boolean
        get() = this == LOCAL || this == AI
}

enum class MatchWinMode {
    STANDARD,
    ELIMINATION,
    SANDBOX,
}

enum class MatchPlayerStatus {
    ACTIVE,
    ELIMINATED,
}

enum class MatchEliminationReason {
    LOST_SURVIVAL_PIVOT,
    ELIMINATED_ALL_UNITS,
    SURRENDERED,
}

enum class MatchOutcomeKind {
    ONGOING,
    TEAM_VICTORY,
    DRAW,
}

data class MatchRulesContract(
    val winMode: MatchWinMode = MatchWinMode.SANDBOX,
    val incomeMultiplier: Float = 1.0f,
) {
    init {
        require(incomeMultiplier.isFinite() && incomeMultiplier >= 0f) {
            "incomeMultiplier must be finite and nonnegative: $incomeMultiplier"
        }
    }
}

data class PlayerMatchStats(
    val playerId: String,
    val teamId: String?,
    val status: MatchPlayerStatus,
    val eliminationReason: MatchEliminationReason? = null,
    val eliminatedAtStep: Long? = null,
    val unitsProduced: Int = 0,
    val buildingsConstructed: Int = 0,
    val unitsKilled: Int = 0,
    val unitsLost: Int = 0,
    val totalIncomeCredits: Double = 0.0,
)

/**
 * Read-only per-seat economy and army summary exposed ONLY for pure all-AI offline spectator
 * matches (zero [PlayerControl.LOCAL] seats) or post-match replay (`ENG-P024-009` / `ADR-015`).
 */
data class SpectatorPlayerSummary(
    val playerId: String,
    val teamId: String?,
    val credits: Long,
    val incomePerSecond: Double,
    val mobileUnitCount: Int,
    val buildingCount: Int,
    val totalAliveCount: Int,
    val eliminated: Boolean,
)

enum class MatchTimelineMetric {
    TOTAL_INCOME,
    ARMY_VALUE,
    KILL_VALUE,
    UNIT_COUNT,
}

data class PlayerTimelinePoint(
    val playerId: String,
    val totalIncomeCredits: Long,
    val armyValueCredits: Long,
    val killValueCredits: Long,
    val unitCount: Int,
) {
    fun valueFor(metric: MatchTimelineMetric): Long = when (metric) {
        MatchTimelineMetric.TOTAL_INCOME -> totalIncomeCredits
        MatchTimelineMetric.ARMY_VALUE -> armyValueCredits
        MatchTimelineMetric.KILL_VALUE -> killValueCredits
        MatchTimelineMetric.UNIT_COUNT -> unitCount.toLong()
    }
}

data class MatchTimelineSample(
    val stepIndex: Long,
    val simulationTime: Double,
    val players: List<PlayerTimelinePoint>,
)

data class PlayerEliminationBreakpoint(
    val playerId: String,
    val stepIndex: Long,
    val totalIncomeCredits: Long,
    val killValueCredits: Long,
) {
    fun valueFor(metric: MatchTimelineMetric): Long = when (metric) {
        MatchTimelineMetric.TOTAL_INCOME -> totalIncomeCredits
        MatchTimelineMetric.ARMY_VALUE -> 0L
        MatchTimelineMetric.KILL_VALUE -> killValueCredits
        MatchTimelineMetric.UNIT_COUNT -> 0L
    }
}

/**
 * Authoritative 300-step (`5s`) 4-metric post-match / replay / pure-AI-spectator timeline series.
 * Never injected into live mid-match [PlayerObservation].
 */
data class MatchTimelineSeries(
    val sampleIntervalSteps: Long,
    val participantIds: List<String>,
    val eliminatedAtSteps: Map<String, Long>,
    val samples: List<MatchTimelineSample>,
    val eliminationBreakpoints: Map<String, PlayerEliminationBreakpoint> = emptyMap(),
) {
    companion object {
        val EMPTY: MatchTimelineSeries = MatchTimelineSeries(
            sampleIntervalSteps = 300L,
            participantIds = emptyList(),
            eliminatedAtSteps = emptyMap(),
            samples = emptyList(),
            eliminationBreakpoints = emptyMap(),
        )
    }
}

class MatchOutcomeObservation(
    val winMode: MatchWinMode,
    val kind: MatchOutcomeKind,
    val winningTeamId: String?,
    winningPlayerIds: Set<String> = emptySet(),
    val finishedAtStep: Long? = null,
    val finishedAtTime: Double? = null,
    playerStats: List<PlayerMatchStats> = emptyList(),
) {
    val winningPlayerIds: Set<String> = Collections.unmodifiableSet(LinkedHashSet(winningPlayerIds))
    val playerStats: List<PlayerMatchStats> = immutable(playerStats)
    val isFinished: Boolean get() = kind != MatchOutcomeKind.ONGOING

    fun statusOf(playerId: String): MatchPlayerStatus? =
        playerStats.firstOrNull { it.playerId == playerId }?.status

    override fun equals(other: Any?): Boolean =
        other is MatchOutcomeObservation &&
            winMode == other.winMode &&
            kind == other.kind &&
            winningTeamId == other.winningTeamId &&
            winningPlayerIds == other.winningPlayerIds &&
            finishedAtStep == other.finishedAtStep &&
            finishedAtTime == other.finishedAtTime &&
            playerStats == other.playerStats

    override fun hashCode(): Int {
        var result = winMode.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + (winningTeamId?.hashCode() ?: 0)
        result = 31 * result + winningPlayerIds.hashCode()
        result = 31 * result + (finishedAtStep?.hashCode() ?: 0)
        result = 31 * result + (finishedAtTime?.hashCode() ?: 0)
        result = 31 * result + playerStats.hashCode()
        return result
    }
}

data class Player(val playerId: String, val control: PlayerControl, val teamId: String? = null)

/** Opaque local capability. Display IDs may repeat across independent runs; identity may not. */
class WorldHandle internal constructor(val id: String)

/**
 * [pathPointRadius] controls independent planner waypoint consumption.
 * [targetRadius] is retained as a validated legacy input for old scenario/DTO identities.
 * Ordinary Move completion now uses the near-target time rule (7/16/36); the final
 * propulsion waypoint's zero-target gate is independently fixed at squared distance 16.
 */
data class MovementContract(val pathPointRadius: Double, val targetRadius: Double)

data class UnitSpawn(
    val unitId: String,
    val ownerPlayerId: String,
    val typeId: String,
    val position: Position,
    val heading: Double,
    val height: Double = 0.0,
    val initialPatrolWaypoints: List<Position> = emptyList(),
    val initialAttackTargetId: String? = null,
    val initialSubmarineSurfaced: Boolean? = null,
    val initialAttachmentOverrides: Map<Int, String> = emptyMap(),
    val immortalTarget: Boolean = false,
    val exhibitionPedestal: Boolean = false,
    val pacifistShowcase: Boolean = false,
    val exhibitionHoldPosition: Boolean = false,
    val exhibitionKeepAlive: Boolean = false,
    val worldId: String? = null,
)

/**
 * Authoritative sub-world entry in a multi-world [Scenario] (`ADR-031` / `ENG-P039-003`).
 * All sub-worlds share player seats, diplomacy, economy/production ledgers, and authoritative
 * `stepIndex`, while strictly isolating terrain, buildings, spatial buckets, flow fields, and fog.
 */
data class ScenarioSubWorld(
    val worldId: String,
    val map: MapDefinition,
    val wakeOnEnter: Boolean = false,
    val displayName: String? = null,
    val initiallySelectable: Boolean = true,
)

/**
 * Bidirectional or directional strip-region transfer binding evaluated at step end with spatial
 * hysteresis deadzone protection (`ENG-P039-003`). Feeds into the unified B-wave centroid trigger bus.
 */
data class RegionTransferLink(
    val linkId: String,
    val sourceWorldId: String,
    val sourceObjectName: String,
    val targetWorldId: String,
    val targetObjectName: String,
    val deadzoneTiles: Double = SandboxCommands.DEFAULT_TP_DEADZONE_TILES,
)

data class Scenario(
    val scenarioId: String,
    val map: MapDefinition,
    val unitDefinitions: Map<String, UnitDefinition>,
    val players: List<Player>,
    val units: List<UnitSpawn>,
    val coordinateModel: CoordinateModel,
    val timeModel: TimeModel,
    val movementContract: MovementContract?,
    val automaticVision: KnowledgeRules? = null,
    val combatContract: CombatContract? = null,
    val economyContract: EconomyContract? = null,
    val maintenanceContract: MaintenanceContract? = null,
    val nukesEnabled: Boolean = true,
    val matchRulesContract: MatchRulesContract? = null,
    val subWorlds: List<ScenarioSubWorld> = emptyList(),
    val defaultWorldId: String = DEFAULT_SUB_WORLD_ID,
    val compiledScript: com.rustedwarfare.reforge.core.sim.script.CompiledMapScript? = null,
    val scriptEntry: String? = null,
    val scriptSources: Map<String, String> = emptyMap(),
) {
    val isMultiWorld: Boolean
        get() = subWorlds.size > 1

    fun effectiveSubWorlds(): List<ScenarioSubWorld> =
        if (subWorlds.isNotEmpty()) subWorlds
        else listOf(ScenarioSubWorld(defaultWorldId, map, wakeOnEnter = false))

    fun subWorld(worldId: String): ScenarioSubWorld? =
        if (subWorlds.isEmpty()) {
            if (worldId == defaultWorldId) ScenarioSubWorld(defaultWorldId, map, wakeOnEnter = false) else null
        } else {
            subWorlds.firstOrNull { it.worldId == worldId }
        }

    fun mapForWorld(worldId: String): MapDefinition =
        requireNotNull(subWorld(worldId)) { "Unknown sub-world '$worldId'" }.map

    companion object {
        const val DEFAULT_SUB_WORLD_ID: String = "main"

        fun fromMapPackage(
            scenarioId: String,
            mapPackage: LoadedMapPackage,
            unitDefinitions: Map<String, UnitDefinition>,
            players: List<Player>,
            units: List<UnitSpawn>,
            coordinateModel: CoordinateModel,
            timeModel: TimeModel,
            movementContract: MovementContract?,
            automaticVision: KnowledgeRules? = null,
            combatContract: CombatContract? = null,
            economyContract: EconomyContract? = null,
            maintenanceContract: MaintenanceContract? = null,
            nukesEnabled: Boolean = true,
            matchRulesContract: MatchRulesContract? = null,
        ): Scenario = Scenario(
            scenarioId = scenarioId,
            map = mapPackage.defaultSubWorld.map,
            unitDefinitions = unitDefinitions,
            players = players,
            units = units,
            coordinateModel = coordinateModel,
            timeModel = timeModel,
            movementContract = movementContract,
            automaticVision = automaticVision,
            combatContract = combatContract,
            economyContract = economyContract,
            maintenanceContract = maintenanceContract,
            nukesEnabled = nukesEnabled,
            matchRulesContract = matchRulesContract,
            subWorlds = mapPackage.worlds.map { ScenarioSubWorld(it.id, it.map, it.wakeOnEnter, it.rulesOverride["title"], it.initiallySelectable) },
            defaultWorldId = mapPackage.defaultWorldId,
            compiledScript = mapPackage.compiledScript,
            scriptEntry = mapPackage.entryScript,
            scriptSources = mapPackage.scripts,
        )
    }
}

data class EconomyContract(val initialBalances: Map<String, Long>)

/** Explicit finite maintenance capability; caller-owned maps cannot change a live world's prices. */
class MaintenanceContract(basePrices: Map<String, Long>) {
    val basePrices: Map<String, Long> = Collections.unmodifiableMap(LinkedHashMap(basePrices))

    companion object {
        /** A deployed mobile bunker occupies a footprint but is still a combat unit. */
        fun requiredBuildingTypeIds(definitions: Map<String, UnitDefinition>): Set<String> =
            definitions.filterValues { it.building != null && !Bunker.supports(it) && !it.isDeployableBuildingForm }.keys
    }
}

/** Trusted deterministic scene input, unrelated to command/display string IDs. */
data class CombatContract(val worldSeed: Int, val initialFrameCounter: Int,
    val unitObjectIds: Map<String, Long>, val nextObjectId: Long)

data class Step(val stepIndex: Long, val delta: Double, val deltaUnit: String)

enum class MovementState { IDLE, MOVING, DECELERATING, BLOCKED }

enum class UnitTaskKind {
    MOVE,
    ATTACK_MOVE,
    ATTACK,
    PATROL,
    RALLY_WAIT,
    GUARD,
    BUILD,
    CONSTRUCT,
    RECLAIM,
    LOAD_INTO,
    LOAD_UP,
    UNLOAD,
    ;

    internal val isPointMarch: Boolean
        get() = this == MOVE || this == ATTACK_MOVE
}

/** Owner control intent; temporary combat targets never become stored patrol or attack-move points. */
data class UnitTask(
    val kind: UnitTaskKind,
    val actionId: String,
    val target: Position? = null,
    val targetUnitId: String? = null,
    val atStep: Long? = null,
    val buildingTypeId: String? = null,
    val buildingNonce: String? = null,
    val automaticRepair: Boolean = false,
    val extraWorkRange: Float = 0f,
    val blueprintId: String? = null,
    internal val startsAfterFactoryExit: Boolean = false,
    internal val factoryExit: Boolean = false,
    internal val motionContract: MotionContract? = null,
    internal val cohortEscort: Boolean = false,
    internal val guardReturningToAnchor: Boolean = false,
    internal val queuedPendingStart: Boolean = false,
    internal val cohortMissionId: Long? = null,
    internal val patrolLegId: Int? = null,
    internal val rallyTier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
    internal val rallyTimeoutSteps: Long? = null,
    internal val formationTargetHeading: Double? = null,
    internal val rallyApproachLinkId: String? = null,
    internal val remainingModTime: Double? = null,
) {
    /**
     * Returns the snapped placement center for a queued [UnitTaskKind.BUILD] order so client
     * queued-ghost rendering and self-overlap checks (`ENG-P018-007`) match core construction snapping.
     */
    fun snappedBuildPosition(definitions: Map<String, UnitDefinition>): Position? {
        if (kind != UnitTaskKind.BUILD) return null
        val raw = target ?: return null
        val anchor = buildingTypeId?.let { definitions[it]?.building?.anchor }
        return ConstructionPlacement.snap(raw, anchor)
    }
}

data class SimulationError(val code: String, val message: String)

sealed interface InitResult {
    data class Accepted(val context: SimulationContext) : InitResult
    data class Rejected(val error: SimulationError) : InitResult
}

sealed interface ActionResult {
    val actionId: String

    data class Accepted(
        override val actionId: String,
        private val rawEvents: List<Event> = emptyList(),
        val queuedForStep: Long? = null,
    ) : ActionResult {
        val events: List<Event> = immutable(rawEvents)
    }

    data class Rejected(
        override val actionId: String,
        val error: SimulationError,
    ) : ActionResult
}

sealed interface CloseResult {
    data object Closed : CloseResult
    data object AlreadyClosed : CloseResult
}

/**
 * Unit-to-unit contact envelope mode for deterministic kinematics benchmarks and baseline ablations.
 */
enum class EnvelopeMode {
    /** Three-tier progressive envelope: shrunk rigid core + 100% strong-soft shell + 125% weak-soft breathing zone. */
    THREE_TIER_PROGRESSIVE,
    /** Full rigid-hull degradation: every unit behaves as strictExteriorWall (hardCoreScale = 1.0, zero soft compression). */
    STRICT_HARD_HULL,
}

/**
 * Public, orthogonal kinematics & local-avoidance configuration for deterministic benchmarks and research baselines.
 */
data class KinematicsExperimentConfig(
    val enableOrca: Boolean = true,
    val orcaMaxNeighbors: Int = 24,
    val adaptiveOpenWaterNeighbors: Boolean = true,
    val enableSoftSeparation: Boolean = true,
    val envelopeMode: EnvelopeMode = EnvelopeMode.THREE_TIER_PROGRESSIVE,
    val enableFlowGateCongestion: Boolean = true,
    val avoidanceThreads: Int = 1,
) {
    init {
        require(orcaMaxNeighbors in 1..24) { "orcaMaxNeighbors must be in 1..24, got $orcaMaxNeighbors" }
        require(avoidanceThreads >= 1) { "avoidanceThreads must be >= 1, got $avoidanceThreads" }
    }

    companion object {
        val DEFAULT: KinematicsExperimentConfig = KinematicsExperimentConfig()

        val ORCA_PLUS_SOFT: KinematicsExperimentConfig = KinematicsExperimentConfig(
            enableOrca = true,
            enableSoftSeparation = true,
            envelopeMode = EnvelopeMode.THREE_TIER_PROGRESSIVE,
        )

        val ORCA_ONLY: KinematicsExperimentConfig = KinematicsExperimentConfig(
            enableOrca = true,
            enableSoftSeparation = false,
            envelopeMode = EnvelopeMode.THREE_TIER_PROGRESSIVE,
        )

        val SOFT_ONLY: KinematicsExperimentConfig = KinematicsExperimentConfig(
            enableOrca = false,
            enableSoftSeparation = true,
            envelopeMode = EnvelopeMode.THREE_TIER_PROGRESSIVE,
        )

        val FLOW_ONLY: KinematicsExperimentConfig = KinematicsExperimentConfig(
            enableOrca = false,
            enableSoftSeparation = false,
            envelopeMode = EnvelopeMode.THREE_TIER_PROGRESSIVE,
        )

        val STRICT_HARD_HULL: KinematicsExperimentConfig = KinematicsExperimentConfig(
            enableOrca = true,
            enableSoftSeparation = false,
            envelopeMode = EnvelopeMode.STRICT_HARD_HULL,
        )
    }
}

internal fun <T> immutable(values: Collection<T>): List<T> =
    Collections.unmodifiableList(ArrayList(values))

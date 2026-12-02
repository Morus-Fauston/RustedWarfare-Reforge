package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.isDeployableBuildingForm
import com.rustedwarfare.reforge.core.content.GroundProjectileProfile
import com.rustedwarfare.reforge.core.content.NativeMissileProfile
import com.rustedwarfare.reforge.core.content.CustomBallisticProfile
import com.rustedwarfare.reforge.core.content.DeathExplosionProfile
import com.rustedwarfare.reforge.core.content.ScoutPayloadStage
import java.util.Collections
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot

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

enum class KnownTerrainKind {
    UNKNOWN,
    LAND,
    WATER,
    CLIFF,
    IMPASSABLE,
}

enum class ConstructionPreviewState {
    CLEAR,
    BLOCKED,
    UNEXPLORED,
}

data class CoreConstructionPreview(
    val typeId: String,
    val position: Position,
    val state: ConstructionPreviewState,
    val cells: List<Pair<Int, Int>>,
)

/**
 * Fog-filtered static & player-known terrain mask backing [PlayerObservation]'s safe resource-pool,
 * terrain, and construction-preview queries. Unexplored cells (`!known`) physically store `0` so
 * unseen `MapDefinition` truth is never retained inside a player observation object graph.
 */
internal class PlayerAuthorizedTerrainMask private constructor(
    val widthTiles: Int,
    val heightTiles: Int,
    private val chunks: Array<IntArray>,
    val tileWidth: Int = 20,
    val tileHeight: Int = 20,
) {
    constructor(
        widthTiles: Int,
        heightTiles: Int,
        packedCells: IntArray,
        tileWidth: Int = 20,
        tileHeight: Int = 20,
    ) : this(widthTiles, heightTiles, chunkFromFlat(packedCells), tileWidth, tileHeight)

    private fun bitsAt(index: Int): Int =
        chunks[index ushr CHUNK_SHIFT][index and CHUNK_MASK]

    fun isCellKnown(column: Int, row: Int): Boolean {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return false
        return (bitsAt(row * widthTiles + column) and BIT_KNOWN) != 0
    }

    fun hasKnownResourcePool(column: Int, row: Int): Boolean {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return false
        val bits = bitsAt(row * widthTiles + column)
        return (bits and BIT_KNOWN) != 0 && (bits and BIT_RESOURCE_POOL) != 0
    }

    fun isKnownBuildingBlocked(column: Int, row: Int): Boolean {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return false
        val bits = bitsAt(row * widthTiles + column)
        return (bits and BIT_KNOWN) != 0 && (bits and BIT_BLOCK_BUILDINGS) != 0
    }

    fun hasKnownAuthorizedBuildingCell(column: Int, row: Int): Boolean {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return false
        val bits = bitsAt(row * widthTiles + column)
        return (bits and BIT_KNOWN) != 0 && (bits and BIT_AUTHORIZED_BUILDING_CELL) != 0
    }

    fun isKnownStaticTerrainPassable(column: Int, row: Int, movementType: com.rustedwarfare.reforge.core.content.MovementType): Boolean {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return false
        val bits = bitsAt(row * widthTiles + column)
        if ((bits and BIT_KNOWN) == 0) return false
        return when (movementType) {
            com.rustedwarfare.reforge.core.content.MovementType.NONE -> false
            com.rustedwarfare.reforge.core.content.MovementType.AIR -> true
            com.rustedwarfare.reforge.core.content.MovementType.LAND -> (bits and BIT_STATIC_PASS_LAND) != 0
            com.rustedwarfare.reforge.core.content.MovementType.WATER -> (bits and BIT_STATIC_PASS_WATER) != 0
            com.rustedwarfare.reforge.core.content.MovementType.HOVER -> (bits and BIT_STATIC_PASS_HOVER) != 0
            com.rustedwarfare.reforge.core.content.MovementType.OVER_CLIFF -> (bits and BIT_STATIC_PASS_OVER_CLIFF) != 0
            com.rustedwarfare.reforge.core.content.MovementType.OVER_CLIFF_WATER -> (bits and BIT_STATIC_PASS_OVER_CLIFF_WATER) != 0
        }
    }

    fun isKnownFoundationBlocked(column: Int, row: Int, movementType: com.rustedwarfare.reforge.core.content.MovementType): Boolean {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return true
        val bits = bitsAt(row * widthTiles + column)
        if ((bits and BIT_KNOWN) == 0) return false
        if ((bits and BIT_BLOCK_BUILDINGS) != 0) return true
        if ((bits and BIT_RESOURCE_POOL) != 0) return true
        if (movementType == com.rustedwarfare.reforge.core.content.MovementType.AIR) return false
        val effectiveType = if (movementType == com.rustedwarfare.reforge.core.content.MovementType.NONE) {
            com.rustedwarfare.reforge.core.content.MovementType.LAND
        } else {
            movementType
        }
        return !isKnownStaticTerrainPassable(column, row, effectiveType)
    }

    @Volatile
    private var cachedKnownResourcePools: List<Pair<Int, Int>>? = null

    fun knownResourcePoolCells(): List<Pair<Int, Int>> {
        cachedKnownResourcePools?.let { return it }
        val total = widthTiles * heightTiles
        val out = ArrayList<Pair<Int, Int>>()
        for (chunkIdx in chunks.indices) {
            val chunk = chunks[chunkIdx]
            if (chunk === EMPTY_CHUNK) continue
            val base = chunkIdx shl CHUNK_SHIFT
            val end = minOf(CHUNK_SIZE, total - base)
            for (offset in 0 until end) {
                val bits = chunk[offset]
                if ((bits and BIT_KNOWN) != 0 && (bits and BIT_RESOURCE_POOL) != 0) {
                    val idx = base + offset
                    out += (idx % widthTiles) to (idx / widthTiles)
                }
            }
        }
        val immutableOut = Collections.unmodifiableList(out)
        cachedKnownResourcePools = immutableOut
        return immutableOut
    }

    fun knownTerrainKind(column: Int, row: Int): KnownTerrainKind {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return KnownTerrainKind.UNKNOWN
        val bits = bitsAt(row * widthTiles + column)
        if ((bits and BIT_KNOWN) == 0) return KnownTerrainKind.UNKNOWN
        return when ((bits ushr KIND_SHIFT) and KIND_MASK) {
            KIND_LAND -> KnownTerrainKind.LAND
            KIND_WATER -> KnownTerrainKind.WATER
            KIND_CLIFF -> KnownTerrainKind.CLIFF
            KIND_IMPASSABLE -> KnownTerrainKind.IMPASSABLE
            else -> KnownTerrainKind.UNKNOWN
        }
    }

    fun isKnownTerrainPassable(column: Int, row: Int, movementType: com.rustedwarfare.reforge.core.content.MovementType): Boolean {
        if (column !in 0 until widthTiles || row !in 0 until heightTiles) return false
        val bits = bitsAt(row * widthTiles + column)
        if ((bits and BIT_KNOWN) == 0) return false
        return when (movementType) {
            com.rustedwarfare.reforge.core.content.MovementType.NONE -> false
            com.rustedwarfare.reforge.core.content.MovementType.AIR -> true
            com.rustedwarfare.reforge.core.content.MovementType.LAND -> (bits and BIT_PASS_LAND) != 0
            com.rustedwarfare.reforge.core.content.MovementType.WATER -> (bits and BIT_PASS_WATER) != 0
            com.rustedwarfare.reforge.core.content.MovementType.HOVER -> (bits and BIT_PASS_HOVER) != 0
            com.rustedwarfare.reforge.core.content.MovementType.OVER_CLIFF -> (bits and BIT_PASS_OVER_CLIFF) != 0
            com.rustedwarfare.reforge.core.content.MovementType.OVER_CLIFF_WATER -> (bits and BIT_PASS_OVER_CLIFF_WATER) != 0
        }
    }

    internal fun cowEditor(): CowEditor = CowEditor(this, chunks)

    internal class CowEditor(
        private val origin: PlayerAuthorizedTerrainMask,
        private val baseChunks: Array<IntArray>,
    ) {
        private var nextChunks: Array<IntArray>? = null
        private var dirtyChunks: BooleanArray? = null
        private var built: Boolean = false

        fun set(index: Int, value: Int) {
            check(!built) { "CowEditor cannot be mutated after build()" }
            val cIdx = index ushr CHUNK_SHIFT
            val offset = index and CHUNK_MASK
            val curChunk = nextChunks?.get(cIdx) ?: baseChunks[cIdx]
            if (curChunk[offset] == value) return
            val arr = nextChunks ?: baseChunks.copyOf().also { nextChunks = it }
            val dirty = dirtyChunks ?: BooleanArray(arr.size).also { dirtyChunks = it }
            val writable = if (dirty[cIdx]) {
                arr[cIdx]
            } else {
                val src = arr[cIdx]
                val copy = if (src === EMPTY_CHUNK) IntArray(CHUNK_SIZE) else src.copyOf()
                arr[cIdx] = copy
                dirty[cIdx] = true
                copy
            }
            writable[offset] = value
        }

        fun build(): PlayerAuthorizedTerrainMask {
            built = true
            val arr = nextChunks ?: return origin
            return PlayerAuthorizedTerrainMask(origin.widthTiles, origin.heightTiles, arr, origin.tileWidth, origin.tileHeight)
        }
    }

    companion object {
        private const val CHUNK_SHIFT = 8
        private const val CHUNK_SIZE = 1 shl CHUNK_SHIFT
        private const val CHUNK_MASK = CHUNK_SIZE - 1
        private val EMPTY_CHUNK = IntArray(CHUNK_SIZE)

        internal fun empty(
            widthTiles: Int,
            heightTiles: Int,
            tileWidth: Int = 20,
            tileHeight: Int = 20,
        ): PlayerAuthorizedTerrainMask {
            val total = widthTiles * heightTiles
            val chunkCount = (total + CHUNK_MASK) ushr CHUNK_SHIFT
            val chunks = Array(chunkCount) { EMPTY_CHUNK }
            return PlayerAuthorizedTerrainMask(widthTiles, heightTiles, chunks, tileWidth, tileHeight)
        }

        private fun chunkFromFlat(packedCells: IntArray): Array<IntArray> {
            val total = packedCells.size
            val chunkCount = (total + CHUNK_MASK) ushr CHUNK_SHIFT
            return Array(chunkCount) { cIdx ->
                val base = cIdx shl CHUNK_SHIFT
                val len = minOf(CHUNK_SIZE, total - base)
                var anyNonZero = false
                for (i in 0 until len) {
                    if (packedCells[base + i] != 0) {
                        anyNonZero = true
                        break
                    }
                }
                if (!anyNonZero) {
                    EMPTY_CHUNK
                } else {
                    IntArray(CHUNK_SIZE).also { dst ->
                        System.arraycopy(packedCells, base, dst, 0, len)
                    }
                }
            }
        }
        const val BIT_KNOWN = 1 shl 0
        const val BIT_RESOURCE_POOL = 1 shl 1
        const val BIT_PASS_LAND = 1 shl 2
        const val BIT_PASS_WATER = 1 shl 3
        const val BIT_PASS_HOVER = 1 shl 4
        const val BIT_PASS_OVER_CLIFF = 1 shl 5
        const val BIT_PASS_OVER_CLIFF_WATER = 1 shl 6
        const val BIT_BLOCK_BUILDINGS = 1 shl 7
        const val KIND_SHIFT = 8
        const val KIND_MASK = 0x7
        const val KIND_UNKNOWN = 0
        const val KIND_LAND = 1
        const val KIND_WATER = 2
        const val KIND_CLIFF = 3
        const val KIND_IMPASSABLE = 4
        const val BIT_STATIC_PASS_LAND = 1 shl 11
        const val BIT_STATIC_PASS_WATER = 1 shl 12
        const val BIT_STATIC_PASS_HOVER = 1 shl 13
        const val BIT_STATIC_PASS_OVER_CLIFF = 1 shl 14
        const val BIT_STATIC_PASS_OVER_CLIFF_WATER = 1 shl 15
        const val BIT_AUTHORIZED_BUILDING_CELL = 1 shl 16
        const val ALL_DYNAMIC_PASS_BITS =
            BIT_PASS_LAND or BIT_PASS_WATER or BIT_PASS_HOVER or BIT_PASS_OVER_CLIFF or BIT_PASS_OVER_CLIFF_WATER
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
)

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

/** Trusted host queue state. Nonces and payment details never enter player queue DTOs. */
data class QueuedProductionObservation(val typeId: String, val unitNonce: String,
    val progress: Float, val cost: Long, val rate: Float)

class EconomyObservation private constructor(
    val preciseBalances: Map<String, Double>?,
    eagerBalances: Map<String, Long>?,
    eagerQueued: Map<String, List<QueuedProductionObservation>>?,
    private val lazyDelegate: (() -> EconomyObservation)?,
) {
    constructor(
        balances: Map<String, Long>,
        queuedProduction: Map<String, List<QueuedProductionObservation>> = emptyMap(),
        preciseBalances: Map<String, Double>? = null,
    ) : this(
        preciseBalances = preciseBalances?.let { Collections.unmodifiableMap(LinkedHashMap(it)) },
        eagerBalances = Collections.unmodifiableMap(LinkedHashMap(balances)),
        eagerQueued = Collections.unmodifiableMap(queuedProduction.mapValuesTo(linkedMapOf()) { immutable(it.value) }),
        lazyDelegate = null,
    )

    internal constructor(
        preciseBalances: Map<String, Double>?,
        lazyDelegate: () -> EconomyObservation,
    ) : this(
        preciseBalances = preciseBalances,
        eagerBalances = null,
        eagerQueued = null,
        lazyDelegate = lazyDelegate,
    )

    private var resolvedBalances: Map<String, Long>? = eagerBalances
    private var resolvedQueued: Map<String, List<QueuedProductionObservation>>? = eagerQueued

    val balances: Map<String, Long>
        get() = resolvedBalances ?: checkNotNull(lazyDelegate).invoke().also {
            resolvedBalances = it.balances
            resolvedQueued = it.queuedProduction
        }.balances

    val queuedProduction: Map<String, List<QueuedProductionObservation>>
        get() = resolvedQueued ?: checkNotNull(lazyDelegate).invoke().also {
            resolvedBalances = it.balances
            resolvedQueued = it.queuedProduction
        }.queuedProduction
}

data class ProductionQueueItem(val typeId: String, val progress: Float)

data class UpgradeQueueItem(val actionKey: String, val targetTypeId: String, val progress: Float)

data class PendingUpgradeObservation(val actionKey: String, val targetTypeId: String, val progress: Float,
    val cost: Long, val rate: Float)

class UpgradeObservation private constructor(
    eagerQueues: Map<String, List<PendingUpgradeObservation>>?,
    private val lazyQueues: (() -> Map<String, List<PendingUpgradeObservation>>)?,
) {
    constructor(queues: Map<String, List<PendingUpgradeObservation>>) : this(
        eagerQueues = Collections.unmodifiableMap(queues.mapValuesTo(linkedMapOf()) { immutable(it.value) }),
        lazyQueues = null,
    )

    internal constructor(lazyQueues: () -> Map<String, List<PendingUpgradeObservation>>) : this(
        eagerQueues = null,
        lazyQueues = lazyQueues,
    )

    private var resolvedQueues: Map<String, List<PendingUpgradeObservation>>? = eagerQueues

    val queues: Map<String, List<PendingUpgradeObservation>>
        get() = resolvedQueues ?: checkNotNull(lazyQueues).invoke().also { resolvedQueues = it }
}

class UpgradeQueueObservation(val unitId: String, items: List<UpgradeQueueItem>) {
    val items: List<UpgradeQueueItem> = immutable(items)
    override fun equals(other: Any?): Boolean = other is UpgradeQueueObservation && unitId == other.unitId && items == other.items
    override fun hashCode(): Int = 31 * unitId.hashCode() + items.hashCode()
}

class FactoryQueueObservation(val factoryId: String, items: List<ProductionQueueItem>, val rally: Position? = null) {
    val items: List<ProductionQueueItem> = immutable(items)
    override fun equals(other: Any?): Boolean = other is FactoryQueueObservation &&
        factoryId == other.factoryId && items == other.items && rally == other.rally
    override fun hashCode(): Int = 31 * (31 * factoryId.hashCode() + items.hashCode()) + rally.hashCode()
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
    internal val startsAfterFactoryExit: Boolean = false,
    internal val factoryExit: Boolean = false,
    internal val motionContract: MotionContract? = null,
    internal val cohortEscort: Boolean = false,
    internal val guardReturningToAnchor: Boolean = false,
    internal val queuedPendingStart: Boolean = false,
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

data class UnitObservation(
    val unitId: String,
    val ownerPlayerId: String,
    val typeId: String,
    val position: Position,
    val heading: Double,
    val speed: Double,
    /** Steering-rate state (reference cg), applied only when body steering is invoked. */
    val angularVelocity: Double,
    val moveTarget: Position?,
    val pathPoints: List<Position>,
    val movementState: MovementState,
    val health: Double? = null,
    val maxHealth: Double? = null,
    val alive: Boolean = true,
    val attackTargetId: String? = null,
    val turretHeading: Double = heading,
    val cooldown: Double? = null,
    val height: Double = 0.0,
    val pointDefense: PointDefenseObservation? = null,
    val tasks: List<UnitTask> = emptyList(),
    val constructionProgress: Float = 1f,
    val constructionTargetId: String? = null,
    val mechPose: MechPose? = null,
    val flightPose: FlightPose? = null,
    val waterPose: WaterPose? = null,
    val hoverPose: HoverPose? = null,
    val shield: ShieldObservation? = null,
    val submarine: SubmarineObservation? = null,
    val amphibiousJet: AmphibiousJetObservation? = null,
    /** Trusted-host relation. Carried bodies are excluded from player world observations. */
    val carriedBy: String? = null,
    val transport: TransportObservation? = null,
    val transportExit: TransportExitObservation? = null,
    val energy: EnergyObservation? = null,
    val unitActions: UnitActionsObservation? = null,
    val nuclearDoors: Float? = null,
    val attachment: AttachedUnitObservation? = null,
    val attachmentOverview: AttachmentOverview? = null,
    val factoryRally: Position? = null,
    val moveArrival: MoveArrival? = null,
    val cohortEscortYielding: Boolean = false,
)

data class AttachedUnitObservation(val parentUnitId: String, val slot: Int, val empty: Boolean)
data class AttachmentSlotObservation(val number: Int, val unitId: String, val typeId: String, val progress: Float)
data class AttachmentOverview(val selectedSlot: Int?, val slots: List<AttachmentSlotObservation>)

data class EnergyObservation(val current: Float, val maximum: Float, val recharging: Boolean)
data class UnitActionObservation(val name: String, val queueIndex: Int?, val progress: Float?,
    val cooldownRemaining: Int, val available: Boolean)
data class QueuedUnitActionObservation(val name: String, val progress: Float, val target: Position?)
data class UnitActionsObservation(val actions: List<UnitActionObservation>, val automaticCooldown: Float,
    val stockpile: Int? = null, val queue: List<QueuedUnitActionObservation> = emptyList(),
    val interceptorOnline: Boolean? = null)

data class TransportObservation(val passengerIds: List<String>?, val passengerCount: Int,
    val occupiedSlots: Int, val capacity: Int, val unloading: Boolean, val unloadRemaining: Float?,
    val canUnload: Boolean = false, val passengerTypeIds: List<String> = emptyList())

data class TransportExitObservation(val previousCarrierId: String, val remaining: Float)

/** Actual visible form; future flight intent and the integrator are owner-only. */
data class AmphibiousJetObservation(val flyingIntent: Boolean?, val verticalSpeed: Float?,
    val underwater: Boolean, val surfacePresentation: Boolean,
    val movementType: com.rustedwarfare.reforge.core.content.MovementType,
    val maximumSpeed: Double, val attackRange: Double, val wingFold: Float,
    val phase: Float, val sinkSpeed: Float, val settled: Boolean, val canDive: Boolean? = null)

/** Actual public depth state; control intent and vertical integrator are owner-only. */
data class SubmarineObservation(val surfaceIntent: Boolean?, val verticalSpeed: Float?, val underwater: Boolean,
    val surfacePresentation: Boolean, val maximumSpeed: Double, val attackRange: Double)

/** Visible durability state; no source identity or hidden combat scheduling. */
data class ShieldObservation(val current: Float, val maximum: Float, val displayDamage: Float = 0f)

/** Current visible hover state; its height does not grant the AIR target category. */
data class HoverPose(val velocity: Position, val heightPhase: Double)

/** Visible ordinary water-body state; it has neither legs nor host identities. */
data class WaterPose(val reversing: Boolean, val sinkSpeed: Float, val settled: Boolean)

/** Current visible physical flight state, without host identities or future commands. */
data class FlightPose(val velocity: Position, val height: Double, val heightPhase: Double,
    val rotorPhase: Double, val rotorHeading: Double, val rotorHeightOffset: Double,
    val fall: FlightFallPose? = null)

data class FlightFallPose(val speed: Float, val landed: Boolean, val landedInWater: Boolean, val settled: Boolean)

/** Host-only identity/target and arithmetic state. Never copied into player DTOs. */
data class ProjectileObservation(val objectId: Long, val sourceUnitId: String, val targetUnitId: String?,
    val position: Position, val heading: Double, val remainingLife: Double, val offset: Position, val scatter: Float,
    val height: Double = 0.0, val age: Float = 0f, val deflectionHealth: Float = 1f,
    val intercepted: Boolean = false, val ground: GroundProjectileObservation? = null,
    val missile: MissileObservation? = null, val areaExpansion: AreaExpansionObservation? = null,
    val sourceWeaponName: String? = null, val ballistic: BallisticObservation? = null,
    val appearance: ProjectileAppearance = ProjectileAppearance.STANDARD, val lightning: LightningSegment? = null,
    val beam: BeamSegment? = null, val alwaysVisibleInFog: Boolean = false)

/** Captured endpoint of a visible instant discharge; no host object or hidden future target. */
data class LightningSegment(val end: Position, val endHeight: Double)

/** Current visible beam endpoint, captured without a host target identity. */
data class BeamSegment(val end: Position, val endHeight: Double, val textureOffset: Float = 0f,
    val resourceUnitType: String? = null, val visibleSourceUnitId: String? = null)

/** Open data-driven launch appearance, independent of hidden source identity or closed unit enums. */
data class ProjectileAppearance(
    val name: String,
    val red: Int,
    val green: Int,
    val blue: Int,
    val drawSize: Float,
    val colorHex: String? = null,
    val imageKey: String? = null,
    val drawType: Int? = null,
    val frame: Int? = null,
    val largeHitEffect: Boolean = false,
) : Comparable<ProjectileAppearance> {
    override fun compareTo(other: ProjectileAppearance): Int =
        COMPARE_ORDER.compare(this, other)

    companion object {
        private val COMPARE_ORDER: Comparator<ProjectileAppearance> = compareBy<ProjectileAppearance> { it.name }
            .thenBy { it.red }.thenBy { it.green }.thenBy { it.blue }.thenBy { it.drawSize }
            .thenBy { it.colorHex }.thenBy { it.imageKey }.thenBy { it.drawType }
            .thenBy { it.frame }.thenBy { it.largeHitEffect }
        val STANDARD = ProjectileAppearance("STANDARD", 255, 255, 0, 2f)
        val SUBMARINE_MISSILE = ProjectileAppearance("SUBMARINE_MISSILE", 230, 230, 50, 2f)
        val SUBMARINE_TORPEDO = ProjectileAppearance("SUBMARINE_TORPEDO", 30, 30, 150, 1f)
        val AMPHIBIOUS_LIGHTNING = ProjectileAppearance("AMPHIBIOUS_LIGHTNING", 247, 212, 129, 2f)
        val SPIDER_LIGHTNING = ProjectileAppearance("SPIDER_LIGHTNING", 204, 238, 238, 2f)
        val AA_BEAM = ProjectileAppearance("AA_BEAM", 255, 255, 255, 2f)
        val NUCLEAR = ProjectileAppearance("NUCLEAR", 255, 238, 160, 3f)
        val INTERCEPTOR = ProjectileAppearance("INTERCEPTOR", 238, 238, 0, 2f)
        val SCOUT_PAYLOAD = ProjectileAppearance("SCOUT_PAYLOAD", 238, 238, 0, .9f)
        val BOMBER_BOMB = ProjectileAppearance("BOMBER_BOMB", 0, 0, 0, 1f)
        val BOMBER_DEPTH_CHARGE = ProjectileAppearance("BOMBER_DEPTH_CHARGE", 0, 0, 0, 1f)
        val MECH_FLAME = ProjectileAppearance("MECH_FLAME", 255, 165, 69, .3f)

        fun fromDescriptor(
            descriptor: com.rustedwarfare.reforge.core.content.ProjectileVisualDescriptor?,
            fallback: ProjectileAppearance = STANDARD,
        ): ProjectileAppearance {
            if (descriptor == null) return fallback
            val hasCustom = descriptor.color != null || descriptor.drawSize != null ||
                descriptor.imagePath != null || descriptor.drawType != null ||
                descriptor.frame != null || descriptor.largeHitEffect
            if (!hasCustom) return fallback
            val rgb = parseRgb(descriptor.color) ?: Triple(fallback.red, fallback.green, fallback.blue)
            val customName = descriptor.key?.takeIf { it.isNotBlank() }?.let { "CUSTOM:$it" } ?: fallback.name
            return ProjectileAppearance(
                name = customName,
                red = rgb.first,
                green = rgb.second,
                blue = rgb.third,
                drawSize = descriptor.drawSize ?: fallback.drawSize,
                colorHex = descriptor.color,
                imageKey = descriptor.imagePath?.fileName?.toString(),
                drawType = descriptor.drawType,
                frame = descriptor.frame,
                largeHitEffect = descriptor.largeHitEffect,
            )
        }

        private fun parseRgb(raw: String?): Triple<Int, Int, Int>? {
            val cleaned = raw?.trim()?.removePrefix("#") ?: return null
            val hex = when (cleaned.length) {
                6 -> cleaned
                8 -> cleaned.substring(2)
                else -> return null
            }
            val r = hex.substring(0, 2).toIntOrNull(16) ?: return null
            val g = hex.substring(2, 4).toIntOrNull(16) ?: return null
            val b = hex.substring(4, 6).toIntOrNull(16) ?: return null
            return Triple(r, g, b)
        }
    }
}

class AreaExpansionObservation(val remaining: Float, val radius: Float, hitUnitIds: Set<String>) {
    val hitUnitIds: Set<String> = Collections.unmodifiableSet(LinkedHashSet(hitUnitIds))
}

data class MissileObservation(val speed: Float, val reachedApex: Boolean, val rawAz: Float)

data class BallisticObservation(val speed: Float, val reachedApex: Boolean, val rawAz: Float)

data class GroundProjectileObservation(val targetPosition: Position, val targetHeight: Float, val verticalSpeed: Float,
    val distanceSquared: Float? = null)

data class PointDefenseObservation(val energy: Float, val exhausted: Boolean)

/** One public appearance class. Identical newly visible objects have one token and multiplicity. */
data class VisibleProjectile(val token: String, val multiplicity: Int, val position: Position, val heading: Double,
    val height: Double = 0.0, val parentToken: String? = null, val areaRadius: Float? = null,
    val appearance: ProjectileAppearance = ProjectileAppearance.STANDARD, val lightning: LightningSegment? = null,
    val beam: BeamSegment? = null)

data class ProjectileEventObservation(val kind: String, val projectile: ProjectileObservation, val damage: Double? = null,
    val interceptorUnitId: String? = null)

data class VisibleProjectileEvent(val token: String, val kind: String, val occurrences: Int,
    val position: Position, val heading: Double, val height: Double, val sourceUnitId: String?,
    val targetUnitId: String?, val damage: Double?, val parentToken: String? = null,
    val interceptorUnitId: String? = null, val areaRadius: Float? = null,
    val sourceWeaponName: String? = null, val appearance: ProjectileAppearance = ProjectileAppearance.STANDARD,
    val lightning: LightningSegment? = null, val beam: BeamSegment? = null)

/** Trusted-host state for deterministic replay/rollback verification, absent from player observations. */
class CombatObservation private constructor(
    val frameCounter: Int,
    val nextObjectId: Long,
    eagerWeapons: List<UnitWeaponObservation>?,
    private val lazyWeapons: (() -> List<UnitWeaponObservation>)?,
) {
    constructor(frameCounter: Int, nextObjectId: Long, weapons: List<UnitWeaponObservation>) : this(
        frameCounter = frameCounter,
        nextObjectId = nextObjectId,
        eagerWeapons = immutable(weapons),
        lazyWeapons = null,
    )

    internal constructor(
        frameCounter: Int,
        nextObjectId: Long,
        lazyWeapons: () -> List<UnitWeaponObservation>,
    ) : this(
        frameCounter = frameCounter,
        nextObjectId = nextObjectId,
        eagerWeapons = null,
        lazyWeapons = lazyWeapons,
    )

    private var resolvedWeapons: List<UnitWeaponObservation>? = eagerWeapons

    val objectIdsExhausted: Boolean get() = nextObjectId == Long.MAX_VALUE
    val weapons: List<UnitWeaponObservation>
        get() = resolvedWeapons ?: checkNotNull(lazyWeapons).invoke().also { resolvedWeapons = it }

    override fun equals(other: Any?): Boolean = other is CombatObservation && frameCounter == other.frameCounter &&
        nextObjectId == other.nextObjectId && weapons == other.weapons
    override fun hashCode(): Int = 31 * (31 * frameCounter + nextObjectId.hashCode()) + weapons.hashCode()
}

data class UnitWeaponObservation(val unitId: String, val objectId: Long, val randomCounter: Int,
    val offset: Position, val targetUnitId: String?, val angularVelocity: Double,
    val pivot: Position? = null, val muzzle: Position? = null, val cooldown: Double = 0.0,
    val oddShot: Boolean = false, val idle: WeaponIdleObservation? = null,
    val weaponName: String? = null, val warmup: Double = 0.0, val turretHeading: Double? = null)

data class WeaponIdleObservation(val baseHeading: Double, val timer: Float, val offset: Double,
    val direction: Int, val reached: Boolean, val hold: Float)

data class Event(val kind: String, val unitId: String? = null)

/** Trusted-host birth state; never part of the player projection. */
data class ProducedUnitObservation(val unitId: String, val objectId: Long, val updateKey: String,
    val producerId: String, val birthRemaining: Float)

class ProductionObservation private constructor(
    val lastBirthSerial: Long,
    eagerUnits: List<ProducedUnitObservation>?,
    private val lazyUnits: (() -> List<ProducedUnitObservation>)?,
) {
    constructor(lastBirthSerial: Long, units: List<ProducedUnitObservation>) : this(
        lastBirthSerial = lastBirthSerial,
        eagerUnits = immutable(units),
        lazyUnits = null,
    )

    internal constructor(
        lastBirthSerial: Long,
        lazyUnits: () -> List<ProducedUnitObservation>,
    ) : this(
        lastBirthSerial = lastBirthSerial,
        eagerUnits = null,
        lazyUnits = lazyUnits,
    )

    private var resolvedUnits: List<ProducedUnitObservation>? = eagerUnits

    val units: List<ProducedUnitObservation>
        get() = resolvedUnits ?: checkNotNull(lazyUnits).invoke().also { resolvedUnits = it }
}

data class ConstructedBuildingObservation(val unitId: String, val objectId: Long, val updateKey: String, val progress: Float)

/** Trusted host income phase; never included in player observations. */
data class IncomeStateObservation(val unitId: String, val elapsed: Float)
data class ConstructionWorkerObservation(val unitId: String, val elapsed: Float, val retryTime: Int,
    val preparation: Float, val working: Boolean, val previousTargetActive: Boolean,
    val singleNodePathCount: Byte = 0, val logicalRequestX: Float? = null, val logicalRequestY: Float? = null,
    val movementRequested: Boolean = false, val pendingPathNodeCounts: List<Int> = emptyList(),
    val consumedPathNodeCounts: List<Int> = emptyList(), val qBeforeDispatch: Byte = 0)
/** Trusted host diagnostics, excluded from player observations. */
class ConstructionObservation private constructor(
    val clock: Int,
    eagerBuildings: List<ConstructedBuildingObservation>?,
    eagerWorkers: List<ConstructionWorkerObservation>?,
    eagerNonces: Map<String, Set<String>>?,
    private val lazyDelegate: (() -> ConstructionObservation)?,
) {
    constructor(
        clock: Int,
        buildings: List<ConstructedBuildingObservation>,
        workers: List<ConstructionWorkerObservation>,
        nonces: Map<String, Set<String>>,
    ) : this(
        clock = clock,
        eagerBuildings = immutable(buildings),
        eagerWorkers = immutable(workers),
        eagerNonces = Collections.unmodifiableMap(nonces.mapValues { Collections.unmodifiableSet(LinkedHashSet(it.value)) }),
        lazyDelegate = null,
    )

    internal constructor(
        clock: Int,
        lazyDelegate: () -> ConstructionObservation,
    ) : this(
        clock = clock,
        eagerBuildings = null,
        eagerWorkers = null,
        eagerNonces = null,
        lazyDelegate = lazyDelegate,
    )

    private var resolvedBuildings: List<ConstructedBuildingObservation>? = eagerBuildings
    private var resolvedWorkers: List<ConstructionWorkerObservation>? = eagerWorkers
    private var resolvedNonces: Map<String, Set<String>>? = eagerNonces

    private fun resolveDelegate(): ConstructionObservation = checkNotNull(lazyDelegate).invoke().also {
        resolvedBuildings = it.buildings
        resolvedWorkers = it.workers
        resolvedNonces = it.nonces
    }

    val buildings: List<ConstructedBuildingObservation>
        get() = resolvedBuildings ?: resolveDelegate().buildings
    val workers: List<ConstructionWorkerObservation>
        get() = resolvedWorkers ?: resolveDelegate().workers
    val nonces: Map<String, Set<String>>
        get() = resolvedNonces ?: resolveDelegate().nonces
}

internal class LazyObservationPayload(
    units: List<UnitObservation>,
    projectiles: List<ProjectileObservation>,
    val combat: CombatObservation?,
    val economy: EconomyObservation?,
    val production: ProductionObservation?,
    val upgrades: UpgradeObservation?,
    val construction: ConstructionObservation?,
    incomeStates: List<IncomeStateObservation>,
    reclaimedUnitIds: List<String>?,
) {
    val units: List<UnitObservation> = immutable(units)
    val projectiles: List<ProjectileObservation> = immutable(projectiles)
    val incomeStates: List<IncomeStateObservation> = immutable(incomeStates)
    val reclaimedUnitIds: List<String>? = reclaimedUnitIds?.let { immutable(it) }
}

class Observation private constructor(
    val sampleId: String,
    val worldId: String,
    val scenarioId: String,
    val stepIndex: Long,
    val simulationTime: Double,
    events: List<Event>,
    actionResults: List<ActionResult>,
    projectileEvents: List<ProjectileEventObservation>,
    soundTriggers: List<SoundTriggerObservation>,
    val combat: CombatObservation?,
    val economy: EconomyObservation?,
    val production: ProductionObservation?,
    val upgrades: UpgradeObservation?,
    val construction: ConstructionObservation?,
    eagerPayload: LazyObservationPayload?,
    lazySupplier: (() -> LazyObservationPayload)?,
    internal val timedSoundTriggers: List<Pair<Long, SoundTriggerObservation>>? = null,
    val matchOutcome: MatchOutcomeObservation? = null,
) {
    constructor(
        sampleId: String,
        worldId: String,
        scenarioId: String,
        stepIndex: Long,
        simulationTime: Double,
        units: List<UnitObservation>,
        events: List<Event>,
        actionResults: List<ActionResult>,
        projectiles: List<ProjectileObservation> = emptyList(),
        combat: CombatObservation? = null,
        projectileEvents: List<ProjectileEventObservation> = emptyList(),
        economy: EconomyObservation? = null,
        production: ProductionObservation? = null,
        upgrades: UpgradeObservation? = null,
        construction: ConstructionObservation? = null,
        incomeStates: List<IncomeStateObservation> = emptyList(),
        reclaimedUnitIds: List<String>? = null,
        soundTriggers: List<SoundTriggerObservation> = emptyList(),
        matchOutcome: MatchOutcomeObservation? = null,
    ) : this(
        sampleId = sampleId,
        worldId = worldId,
        scenarioId = scenarioId,
        stepIndex = stepIndex,
        simulationTime = simulationTime,
        events = events,
        actionResults = actionResults,
        projectileEvents = projectileEvents,
        soundTriggers = soundTriggers,
        combat = combat,
        economy = economy,
        production = production,
        upgrades = upgrades,
        construction = construction,
        eagerPayload = LazyObservationPayload(
            units = units,
            projectiles = projectiles,
            combat = combat,
            economy = economy,
            production = production,
            upgrades = upgrades,
            construction = construction,
            incomeStates = incomeStates,
            reclaimedUnitIds = reclaimedUnitIds,
        ),
        lazySupplier = null,
        matchOutcome = matchOutcome,
    )

    internal constructor(
        sampleId: String,
        worldId: String,
        scenarioId: String,
        stepIndex: Long,
        simulationTime: Double,
        events: List<Event>,
        actionResults: List<ActionResult>,
        projectileEvents: List<ProjectileEventObservation>,
        soundTriggers: List<SoundTriggerObservation>,
        combat: CombatObservation? = null,
        economy: EconomyObservation? = null,
        production: ProductionObservation? = null,
        upgrades: UpgradeObservation? = null,
        construction: ConstructionObservation? = null,
        timedSoundTriggers: List<Pair<Long, SoundTriggerObservation>>? = null,
        matchOutcome: MatchOutcomeObservation? = null,
        payloadSupplier: () -> LazyObservationPayload,
    ) : this(
        sampleId = sampleId,
        worldId = worldId,
        scenarioId = scenarioId,
        stepIndex = stepIndex,
        simulationTime = simulationTime,
        events = events,
        actionResults = actionResults,
        projectileEvents = projectileEvents,
        soundTriggers = soundTriggers,
        combat = combat,
        economy = economy,
        production = production,
        upgrades = upgrades,
        construction = construction,
        eagerPayload = null,
        lazySupplier = payloadSupplier,
        timedSoundTriggers = timedSoundTriggers,
        matchOutcome = matchOutcome,
    )

    @Volatile
    private var materializedPayload: LazyObservationPayload? = eagerPayload
    private var payloadSupplier: (() -> LazyObservationPayload)? = lazySupplier

    internal val isMaterialized: Boolean
        get() = materializedPayload != null

    internal fun ensureMaterialized(): LazyObservationPayload {
        materializedPayload?.let { return it }
        synchronized(this) {
            materializedPayload?.let { return it }
            val built = checkNotNull(payloadSupplier).invoke()
            materializedPayload = built
            payloadSupplier = null
            return built
        }
    }

    /** Trusted host only; player audio receives authorized parameters, not this list. */
    val soundTriggers: List<SoundTriggerObservation> = immutable(soundTriggers)
    val events: List<Event> = immutable(events)
    val actionResults: List<ActionResult> = immutable(actionResults)
    val projectileEvents: List<ProjectileEventObservation> = immutable(projectileEvents)

    val units: List<UnitObservation> get() = ensureMaterialized().units
    val projectiles: List<ProjectileObservation> get() = ensureMaterialized().projectiles
    val incomeStates: List<IncomeStateObservation> get() = ensureMaterialized().incomeStates
    val reclaimedUnitIds: List<String>? get() = ensureMaterialized().reclaimedUnitIds
}

data class VisibleUnitWeapon(val unitId: String, val weaponName: String, val turretHeading: Double,
    val pivot: Position, val muzzle: Position, val cooldown: Double?,
    val warmup: Double? = null, val targetUnitId: String? = null)

class PlayerObservation internal constructor(
    val sampleId: String,
    val worldId: String,
    val scenarioId: String,
    val playerId: String,
    val stepIndex: Long,
    val simulationTime: Double,
    val vision: VisionSnapshot?,
    val knowledge: KnowledgeSnapshot?,
    units: List<UnitObservation>,
    events: List<Event>,
    actionResults: List<ActionResult>,
    projectiles: List<VisibleProjectile> = emptyList(),
    projectileEvents: List<VisibleProjectileEvent> = emptyList(),
    val balance: Long? = null,
    factoryQueues: List<FactoryQueueObservation> = emptyList(),
    upgradeQueues: List<UpgradeQueueObservation> = emptyList(),
    val credits: Double? = null,
    weapons: List<VisibleUnitWeapon> = emptyList(),
    val matchOutcome: MatchOutcomeObservation? = null,
    private val authorizedTerrain: PlayerAuthorizedTerrainMask? = null,
) {
    val weapons: List<VisibleUnitWeapon> = immutable(weapons)
    val upgradeQueues: List<UpgradeQueueObservation> = immutable(upgradeQueues)
    val factoryQueues: List<FactoryQueueObservation> = immutable(factoryQueues)
    val units: List<UnitObservation> = immutable(units)
    val events: List<Event> = immutable(events)
    val actionResults: List<ActionResult> = immutable(actionResults)
    val projectiles: List<VisibleProjectile> = immutable(projectiles)
    val projectileEvents: List<VisibleProjectileEvent> = immutable(projectileEvents)

    val mapWidthTiles: Int get() = authorizedTerrain?.widthTiles ?: (knowledge?.width ?: 0)
    val mapHeightTiles: Int get() = authorizedTerrain?.heightTiles ?: (knowledge?.height ?: 0)
    val tileWidth: Int get() = authorizedTerrain?.tileWidth ?: 20
    val tileHeight: Int get() = authorizedTerrain?.tileHeight ?: 20

    /** True only when `(column, row)` is in bounds and already explored (`known == true`) by [playerId]. */
    fun isCellKnown(column: Int, row: Int): Boolean =
        authorizedTerrain?.isCellKnown(column, row) ?: false

    /**
     * Fog-safe resource-pool query (`ADR-015`).
     * Unexplored fog cells (`!isCellKnown`) strictly return `false` without consulting `MapDefinition`.
     */
    fun hasKnownResourcePool(column: Int, row: Int): Boolean =
        authorizedTerrain?.hasKnownResourcePool(column, row) ?: false

    /** Returns `(column, row)` coordinates of all currently known (`known == true`) resource-pool tiles. */
    fun knownResourcePoolCells(): List<Pair<Int, Int>> =
        authorizedTerrain?.knownResourcePoolCells() ?: emptyList()

    /** Returns the semantic terrain kind on explored cells, or [KnownTerrainKind.UNKNOWN] on unexplored/out-of-bounds cells. */
    fun knownTerrainKind(column: Int, row: Int): KnownTerrainKind =
        authorizedTerrain?.knownTerrainKind(column, row) ?: KnownTerrainKind.UNKNOWN

    /** Returns whether `(column, row)` is known and passable for [movementType] based solely on player-authorized knowledge. */
    fun isKnownTerrainPassable(
        column: Int,
        row: Int,
        movementType: com.rustedwarfare.reforge.core.content.MovementType = com.rustedwarfare.reforge.core.content.MovementType.LAND,
    ): Boolean = authorizedTerrain?.isKnownTerrainPassable(column, row, movementType) ?: false

    /** True when `(column, row)` is explored and carries the map `blockBuildings` tile flag. */
    fun isKnownBuildingBlocked(column: Int, row: Int): Boolean =
        authorizedTerrain?.isKnownBuildingBlocked(column, row) ?: false

    /** True when `(column, row)` is explored and blocked for ordinary foundation placement of [movementType]. */
    fun isKnownFoundationBlocked(
        column: Int,
        row: Int,
        movementType: com.rustedwarfare.reforge.core.content.MovementType = com.rustedwarfare.reforge.core.content.MovementType.LAND,
    ): Boolean = authorizedTerrain?.isKnownFoundationBlocked(column, row, movementType) ?: false

    /** True when `(column, row)` is explored and occupied by a player-authorized visible or remembered building cell. */
    fun hasKnownAuthorizedBuildingCell(column: Int, row: Int): Boolean =
        authorizedTerrain?.hasKnownAuthorizedBuildingCell(column, row) ?: false

    /**
     * Single-source fog-safe construction placement preview shared by the client HUD and seat AI controllers.
     *
     * Validates map bounds, resource-pool requirement, `blockBuildings` and static terrain foundation passability
     * on explored cells, visible live building footprints, optional own queued build ghosts, and mobile nano-project
     * body clearance without ever consulting unseen `MapDefinition` or hidden enemy units.
     */
    @JvmOverloads
    fun previewConstruction(
        typeId: String,
        order: Position,
        unitDefinitions: Map<String, com.rustedwarfare.reforge.core.content.UnitDefinition>,
        constructorUnitIds: Set<String> = emptySet(),
        checkQueuedSelfOverlap: Boolean = true,
        replacingConstructorQueue: Boolean = false,
    ): CoreConstructionPreview? {
        if (!order.x.isFinite() || !order.y.isFinite()) return null
        val definition = unitDefinitions[typeId] ?: return null
        val wTiles = mapWidthTiles
        val hTiles = mapHeightTiles
        val tw = tileWidth
        val th = tileHeight
        if (wTiles <= 0 || hTiles <= 0 || tw <= 0 || th <= 0) return null
        val position = ConstructionPlacement.snap(order, definition.building?.anchor)
        fun cells(point: Position, building: com.rustedwarfare.reforge.core.content.BuildingProfile): List<Pair<Int, Int>> =
            try {
                ConstructionPlacement.footprint(
                    wTiles, hTiles, tw, th,
                    point, building.placementFootprint, building.anchor,
                ).cells
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
        val building = definition.building ?: com.rustedwarfare.reforge.core.content.BuildingProfile(
            com.rustedwarfare.reforge.core.content.BuildingFootprint(0, 0, 0, 0),
        )
        val candidate = cells(position, building)
        var blocked = candidate.isEmpty() || !ConstructionPlacement.contains(
            wTiles, hTiles, tw, th, position, definition.radius,
        )
        var unknown = false
        if (building.requiresResourcePool) {
            val centerCol = if (position.x == wTiles.toDouble() * tw) wTiles - 1
            else kotlin.math.floor(position.x / tw).toInt()
            val centerRow = if (position.y == hTiles.toDouble() * th) hTiles - 1
            else kotlin.math.floor(position.y / th).toInt()
            if (centerCol !in 0 until wTiles || centerRow !in 0 until hTiles) {
                blocked = true
            } else if (!isCellKnown(centerCol, centerRow)) {
                unknown = true
            } else if (!hasKnownResourcePool(centerCol, centerRow)) {
                blocked = true
            }
        }
        for ((col, row) in candidate) {
            if (col !in 0 until wTiles || row !in 0 until hTiles) {
                blocked = true
                continue
            }
            if (!isCellKnown(col, row)) {
                unknown = true
                continue
            }
            if (!building.requiresResourcePool && isKnownFoundationBlocked(col, row, definition.foundationMovementType)) {
                blocked = true
            }
        }
        val candidateSet = if (candidate.size > 4) candidate.toHashSet() else null
        fun inCandidate(cell: Pair<Int, Int>): Boolean =
            if (candidateSet != null) cell in candidateSet else cell in candidate

        val candReachX = ConstructionPlacement.centerReach(
            tw, building.placementFootprint.left, building.placementFootprint.right, building.anchor?.offsetX,
        )
        val candReachY = ConstructionPlacement.centerReach(
            th, building.placementFootprint.top, building.placementFootprint.bottom, building.anchor?.offsetY,
        )

        if (!blocked && candidate.isNotEmpty()) {
            val overlapsVisibleBuilding = units.any { unit ->
                if (!unit.alive) return@any false
                val bld = unitDefinitions[unit.typeId]?.building ?: return@any false
                val reachX = candReachX + ConstructionPlacement.centerReach(
                    tw, bld.placementFootprint.left, bld.placementFootprint.right, bld.anchor?.offsetX,
                )
                if (kotlin.math.abs(unit.position.x - position.x) > reachX) return@any false
                val reachY = candReachY + ConstructionPlacement.centerReach(
                    th, bld.placementFootprint.top, bld.placementFootprint.bottom, bld.anchor?.offsetY,
                )
                if (kotlin.math.abs(unit.position.y - position.y) > reachY) return@any false
                cells(unit.position, bld).any(::inCandidate)
            }
            if (overlapsVisibleBuilding) blocked = true
        }
        if (!blocked && checkQueuedSelfOverlap && candidate.isNotEmpty()) {
            val overlapsOwnQueuedBuild = units.any { unit ->
                unit.alive && unit.ownerPlayerId == playerId &&
                    (!replacingConstructorQueue || unit.unitId !in constructorUnitIds) &&
                    unit.tasks.any { task ->
                        if (task.kind != UnitTaskKind.BUILD) return@any false
                        val qType = task.buildingTypeId ?: return@any false
                        val qBuilding = unitDefinitions[qType]?.building ?: return@any false
                        val qPos = task.snappedBuildPosition(unitDefinitions) ?: task.target ?: return@any false
                        val reachX = candReachX + ConstructionPlacement.centerReach(
                            tw, qBuilding.placementFootprint.left, qBuilding.placementFootprint.right, qBuilding.anchor?.offsetX,
                        )
                        if (kotlin.math.abs(qPos.x - position.x) > reachX) return@any false
                        val reachY = candReachY + ConstructionPlacement.centerReach(
                            th, qBuilding.placementFootprint.top, qBuilding.placementFootprint.bottom, qBuilding.anchor?.offsetY,
                        )
                        if (kotlin.math.abs(qPos.y - position.y) > reachY) return@any false
                        cells(qPos, qBuilding).any(::inCandidate)
                    }
            }
            if (overlapsOwnQueuedBuild) blocked = true
        }
        if (definition.building == null) {
            val constructors = units.filter { unit ->
                (constructorUnitIds.isEmpty() || unit.unitId in constructorUnitIds) &&
                    unit.alive && unit.ownerPlayerId == playerId && unit.carriedBy == null && unit.attachment == null &&
                    typeId in unitDefinitions[unit.typeId]?.builder?.buildingTypeIds.orEmpty()
            }
            if (constructors.all { creator ->
                    units.any { other ->
                        val shape = unitDefinitions[other.typeId] ?: return@any false
                        other.unitId != creator.unitId && other.alive && other.carriedBy == null && other.attachment == null &&
                            ConstructionPlacement.mobileOverlaps(
                                position,
                                definition.radius,
                                other.position,
                                shape.radius,
                                shape.building != null,
                            )
                    }
                }
            ) {
                blocked = true
            }
        }
        return CoreConstructionPreview(
            typeId = typeId,
            position = position,
            state = when {
                blocked -> ConstructionPreviewState.BLOCKED
                unknown -> ConstructionPreviewState.UNEXPLORED
                else -> ConstructionPreviewState.CLEAR
            },
            cells = Collections.unmodifiableList(candidate),
        )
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

/** One immutable origin shared by candidate copies; never a player DTO. */
internal data class ProducedOrigin(
    val producerId: String,
    val factoryTypeId: String,
    val unitTypeId: String,
    val exitProfile: com.rustedwarfare.reforge.core.content.FactoryExitProfile? = null,
)
internal data class ScoutOrigin(val sourceUnitId: String, val projectileId: Long)

internal data class SubmersibleRuntime(
    var surfaceIntent: Boolean = false,
    var verticalSpeed: Float = 0f,
    var surfacePresentation: Boolean = true,
    var amphibiousState: AmphibiousJetState? = null,
) {
    companion object {
        fun initial(definition: UnitDefinition, height: Double): SubmersibleRuntime? {
            val sub = SubmarineMotion.isSubmersible(definition)
            val amp = definition.amphibiousJet != null
            if (!sub && !amp) return null
            return SubmersibleRuntime(
                surfacePresentation = !sub || height >= UnitLocomotion.SUBMERGED_DEPTH,
                amphibiousState = if (amp) AmphibiousJetState() else null,
            )
        }
    }
}

internal data class FlightRuntime(
    var heightPhase: Double = 0.0,
    var flightIdleTime: Float = 0f,
    var bomberApproach: BomberApproach? = null,
    var flightVelocity: Position = Position(0.0, 0.0),
    var rotorPhase: Double = 0.0,
    var rotorHeightOffset: Double = 0.0,
    var flightLanded: Boolean = false,
    var flightLandedInWater: Boolean = false,
    var sinkSpeed: Float = 0f,
    var waterSettled: Boolean = false,
) {
    companion object {
        val ZERO_POS = Position(0.0, 0.0)

        fun initial(definition: UnitDefinition): FlightRuntime? {
            if (definition.movement.flight == null &&
                definition.movement.hover == null &&
                definition.rotor == null &&
                definition.effectiveVerticalPose == null
            ) return null
            return FlightRuntime(
                rotorHeightOffset = if (definition.rotor == null) 0.0 else 0.1,
            )
        }
    }
}

internal data class BuilderRuntime(
    var constructionProgress: Float = 1f,
    var constructionElapsed: Float = 0f,
    var constructionRetryTime: Int = -9999,
    var constructionPreparation: Float = 0f,
    var constructionWorking: Boolean = false,
    var nanoHeading: Double? = null,
    var previousWorkTargetActive: Boolean = false,
    /** Native r.d is independent of the work preparation and Stop fields. */
    var repairScanElapsed: Float = 0f,
    var reclaimed: Boolean = false,
    var incomeElapsed: Float = 0f,
    var productionSide: Boolean = false,
    var factoryRally: Position? = null,
) {
    companion object {
        fun initial(definition: UnitDefinition, constructionProgress: Float = 1f): BuilderRuntime? {
            if (constructionProgress == 1f &&
                definition.builder == null &&
                definition.maintenance == null &&
                definition.income == null &&
                definition.production == null
            ) return null
            return BuilderRuntime(constructionProgress = constructionProgress)
        }
    }
}

internal data class AttachmentRuntime(
    var attachment: AttachmentBinding? = null,
    var sandboxPreservesPositiveAttachmentHealth: Boolean = false,
    var attachmentIds: Map<Int, String> = emptyMap(),
    var attachmentOffsets: Map<Int, Position> = emptyMap(),
    var openingFallSpeed: Float = 0f,
    var selectedAttachmentSlot: Int? = null,
    var attachmentMoveSpeed: Double? = null,
    var attachmentOrder: AttachmentOrder? = null,
    var attachmentCooldown: Float = 0f,
    var attachmentAutomaticCooldown: Float = 0f,
    var attachmentLaserExhausted: Boolean = false,
    var attachmentInterceptor: AttachmentInterceptorState = AttachmentInterceptorState(),
    var blinkRequest: Position? = null,
    var blinkCooldownUntil: Double = 0.0,
    var blinkUnlocked: Boolean = false,
    var spiderBlink: SpiderBlink? = null,
) {
    companion object {
        val DEFAULT_INTERCEPTOR = AttachmentInterceptorState()

        fun initial(definition: UnitDefinition): AttachmentRuntime? {
            if (definition.attachmentLayout == null &&
                definition.attachmentModule == null &&
                definition.blink == null
            ) return null
            return AttachmentRuntime()
        }
    }
}

internal data class SpecialSystemsRuntime(
    var productionOrigin: ProducedOrigin? = null,
    var scoutOrigin: ScoutOrigin? = null,
    var carriedBy: String? = null,
    var transportState: TransportState? = null,
    var transportExit: TransportExitObservation? = null,
    /** Native placement tests a terrain cell; retain its legal center until the body reenters the ordinary map inset. */
    var nativeTransportPlacement: Boolean = false,
    var customActionState: CustomActionState = DEFAULT_CUSTOM_ACTION,
    var ordnance: OrdnanceState = DEFAULT_ORDNANCE,
    var pointDefense: MutablePointDefense? = null,
    var shield: Float = 0f,
    var shieldDisplayDamage: Float = 0f,
    var energy: Float = 0f,
    var energyRecharging: Boolean = false,
    var mechState: MechState? = null,
    var destroyedWithoutHealth: Boolean = false,
    var immortalTarget: Boolean = false,
    var exhibitionPedestal: Boolean = false,
    var pacifistShowcase: Boolean = false,
    var exhibitionHoldPosition: Boolean = false,
    var exhibitionKeepAlive: Boolean = false,
) {
    fun forkCopy(): SpecialSystemsRuntime = copy(pointDefense = pointDefense?.copy())

    companion object {
        val DEFAULT_CUSTOM_ACTION = CustomActionState()
        val DEFAULT_ORDNANCE = OrdnanceState()

        fun initial(
            definition: UnitDefinition,
            position: Position,
            heading: Double,
            productionOrigin: ProducedOrigin? = null,
            scoutOrigin: ScoutOrigin? = null,
            immortalTarget: Boolean = false,
            exhibitionPedestal: Boolean = false,
            pacifistShowcase: Boolean = false,
            exhibitionHoldPosition: Boolean = false,
            exhibitionKeepAlive: Boolean = false,
        ): SpecialSystemsRuntime? {
            val hasShield = definition.shield != null
            val hasEnergy = definition.energy != null
            val hasPd = definition.pointDefense != null
            val hasMech = definition.mech != null
            val hasTransport = definition.transport != null
            val hasNuke = definition.nuclearSilo != null
            val hasCustom = definition.customActions != null
            val hasShowcaseFlags = immortalTarget || exhibitionPedestal || pacifistShowcase ||
                exhibitionHoldPosition || exhibitionKeepAlive
            if (productionOrigin == null &&
                scoutOrigin == null &&
                !hasShield &&
                !hasEnergy &&
                !hasPd &&
                !hasMech &&
                !hasTransport &&
                !hasNuke &&
                !hasCustom &&
                !hasShowcaseFlags
            ) return null
            return SpecialSystemsRuntime(
                productionOrigin = productionOrigin,
                scoutOrigin = scoutOrigin,
                transportState = if (hasTransport) TransportState() else null,
                pointDefense = definition.pointDefense?.let { MutablePointDefense(it.initialEnergy) },
                shield = definition.shield?.takeUnless { it.startAtZero }?.maximum ?: 0f,
                energy = definition.energy?.maximum ?: 0f,
                mechState = MechMotion.initial(definition, position, heading),
                immortalTarget = immortalTarget,
                exhibitionPedestal = exhibitionPedestal,
                pacifistShowcase = pacifistShowcase,
                exhibitionHoldPosition = exhibitionHoldPosition,
                exhibitionKeepAlive = exhibitionKeepAlive,
            )
        }
    }
}

/** Read-only view retained solely for frozen `core.navigation` (`UnitMovementOrchestrator`); `core.sim` uses `namedWeaponSlots` directly. */
internal class NamedWeaponSlotView(private val slots: Array<MutableCombat>) {
    val values: List<MutableCombat> get() = slots.asList()
}

internal data class MutableUnit(
    val unitId: String,
    val ownerPlayerId: String,
    var typeId: String,
    var definition: UnitDefinition,
    var position: Position,
    var heading: Double,
    var speed: Double = 0.0,
    /** Retained steering-rate state; an idle unit does not integrate it into heading. */
    var angularVelocity: Double = 0.0,
    var nav: UnitNavigationState = UnitNavigationState.EMPTY,
    var movementState: MovementState = MovementState.IDLE,
    var health: Double? = definition.maximumHealth,
    var height: Double = definition.movement.flight?.startingHeightOffset ?: 0.0,
    /** Host identity and deterministic traversal order, never player DTO fields. */
    val objectId: Long? = null,
    val updateKey: String = unitId,
    var birthRemaining: Float = 0f,
    var bodyReversing: Boolean = false,
    /** Custom instance j; retained when the normal locomotion-aim gate is closed. */
    var terrainSpeedMultiplier: Double = 1.0,
    var overLiquid: Boolean = false,
    var lastAttackPathAttemptStep: Long? = null,
    /** Native cj writes health first; the subsequent base health update dispatches death. */
    var deathPending: Boolean = false,
    var taskQueue: UnitTaskQueue = UnitTaskQueue(),
    var attackCommand: ManualAttackCommand? = null,
    var combat: MutableCombat? = definition.combat?.let { MutableCombat(heading) },
    var namedWeaponSlots: Array<MutableCombat>? = NamedWeaponRuntime.initialStates(definition.combat, heading, combat),
    var sharedWeaponTargetId: String? = null,
    var tacticalCombatTargetId: String? = null,
    var submersibleRuntime: SubmersibleRuntime? = SubmersibleRuntime.initial(definition, height),
    var flightRuntime: FlightRuntime? = FlightRuntime.initial(definition),
    var builderRuntime: BuilderRuntime? = BuilderRuntime.initial(definition),
    var attachmentRuntime: AttachmentRuntime? = AttachmentRuntime.initial(definition),
    var specialRuntime: SpecialSystemsRuntime? = SpecialSystemsRuntime.initial(definition, position, heading),
    // Hot per-step navigation scalars stored as sealed private primitives on MutableUnit (copied once per step
    // in StepState.fork) so 60Hz steering avoids 3x per-unit per-substep UnitNavigationState copies while keeping
    // zero public navigation setters on MutableUnit (ENG-P017-005).
    private var _localProgressTime: Double = 0.0,
    private var _lastAvoidHeadingDeg: Double? = null,
    private var _movementRequested: Boolean = false,
    var ownerTeamId: String? = null,
    var ownerTeamResolved: Boolean = false,
) {
    /** Read-only view solely for frozen `core.navigation`; `core.sim` uses [namedWeaponSlots] directly. */
    internal val namedWeapons: NamedWeaponSlotView?
        get() = namedWeaponSlots?.let(::NamedWeaponSlotView)

    internal fun namedWeaponSlot(name: String): MutableCombat? {
        val slots = namedWeaponSlots ?: return null
        val index = definition.combat?.weaponAssembly?.indexOf(name) ?: -1
        return if (index in slots.indices) slots[index] else null
    }

    internal fun requireNamedWeaponSlot(name: String): MutableCombat {
        val slots = checkNotNull(namedWeaponSlots)
        val index = checkNotNull(definition.combat).weaponAssembly.indexOf(name)
        check(index in slots.indices) { "Unknown named weapon slot '$name' for ${definition.id}" }
        return slots[index]
    }
    private fun ensureSubmersible(): SubmersibleRuntime = submersibleRuntime ?: SubmersibleRuntime(
        surfacePresentation = !SubmarineMotion.isSubmersible(definition) || height >= UnitLocomotion.SUBMERGED_DEPTH,
        amphibiousState = if (definition.amphibiousJet != null) AmphibiousJetState() else null,
    ).also { submersibleRuntime = it }

    private fun ensureFlight(): FlightRuntime = flightRuntime ?: FlightRuntime(
        rotorHeightOffset = if (definition.rotor == null) 0.0 else 0.1,
    ).also { flightRuntime = it }

    private fun ensureBuilder(): BuilderRuntime = builderRuntime ?: BuilderRuntime().also { builderRuntime = it }

    private fun ensureAttachment(): AttachmentRuntime = attachmentRuntime ?: AttachmentRuntime().also { attachmentRuntime = it }

    private fun ensureSpecial(): SpecialSystemsRuntime = specialRuntime ?: SpecialSystemsRuntime().also { specialRuntime = it }

    fun forkCopy(): MutableUnit {
        val clonedCombat = combat?.copy()
        val clonedNamed = namedWeaponSlots?.let { weapons ->
            Array(weapons.size) { i ->
                val state = weapons[i]
                if (state === combat) checkNotNull(clonedCombat) else state.copy()
            }
        }
        return copy(
            combat = clonedCombat,
            namedWeaponSlots = clonedNamed,
            submersibleRuntime = submersibleRuntime?.copy(),
            flightRuntime = flightRuntime?.copy(),
            builderRuntime = builderRuntime?.copy(),
            attachmentRuntime = attachmentRuntime?.copy(),
            specialRuntime = specialRuntime?.forkCopy(),
        )
    }

    var submarineSurfaceIntent: Boolean
        get() = submersibleRuntime?.surfaceIntent ?: false
        set(value) {
            if (submersibleRuntime == null && !value) return
            ensureSubmersible().surfaceIntent = value
        }

    var submarineVerticalSpeed: Float
        get() = submersibleRuntime?.verticalSpeed ?: 0f
        set(value) {
            if (submersibleRuntime == null && value == 0f) return
            ensureSubmersible().verticalSpeed = value
        }

    var submarineSurfacePresentation: Boolean
        get() = submersibleRuntime?.surfacePresentation
            ?: (!SubmarineMotion.isSubmersible(definition) || height >= UnitLocomotion.SUBMERGED_DEPTH)
        set(value) {
            val defaultVal = !SubmarineMotion.isSubmersible(definition) || height >= UnitLocomotion.SUBMERGED_DEPTH
            if (submersibleRuntime == null && value == defaultVal) return
            ensureSubmersible().surfacePresentation = value
        }

    var amphibiousState: AmphibiousJetState?
        get() = submersibleRuntime?.amphibiousState
        set(value) {
            if (submersibleRuntime == null && value == null) return
            ensureSubmersible().amphibiousState = value
        }

    var heightPhase: Double
        get() = flightRuntime?.heightPhase ?: 0.0
        set(value) {
            if (flightRuntime == null && value == 0.0) return
            ensureFlight().heightPhase = value
        }

    var flightIdleTime: Float
        get() = flightRuntime?.flightIdleTime ?: 0f
        set(value) {
            if (flightRuntime == null && value == 0f) return
            ensureFlight().flightIdleTime = value
        }

    var bomberApproach: BomberApproach?
        get() = flightRuntime?.bomberApproach
        set(value) {
            if (flightRuntime == null && value == null) return
            ensureFlight().bomberApproach = value
        }

    var flightVelocity: Position
        get() = flightRuntime?.flightVelocity ?: FlightRuntime.ZERO_POS
        set(value) {
            if (flightRuntime == null && value == FlightRuntime.ZERO_POS) return
            ensureFlight().flightVelocity = value
        }

    var rotorPhase: Double
        get() = flightRuntime?.rotorPhase ?: 0.0
        set(value) {
            if (flightRuntime == null && value == 0.0) return
            ensureFlight().rotorPhase = value
        }

    var rotorHeightOffset: Double
        get() = flightRuntime?.rotorHeightOffset ?: if (definition.rotor == null) 0.0 else 0.1
        set(value) {
            val defaultVal = if (definition.rotor == null) 0.0 else 0.1
            if (flightRuntime == null && value == defaultVal) return
            ensureFlight().rotorHeightOffset = value
        }

    var flightLanded: Boolean
        get() = flightRuntime?.flightLanded ?: false
        set(value) {
            if (flightRuntime == null && !value) return
            ensureFlight().flightLanded = value
        }

    var flightLandedInWater: Boolean
        get() = flightRuntime?.flightLandedInWater ?: false
        set(value) {
            if (flightRuntime == null && !value) return
            ensureFlight().flightLandedInWater = value
        }

    var sinkSpeed: Float
        get() = flightRuntime?.sinkSpeed ?: 0f
        set(value) {
            if (flightRuntime == null && value == 0f) return
            ensureFlight().sinkSpeed = value
        }

    var waterSettled: Boolean
        get() = flightRuntime?.waterSettled ?: false
        set(value) {
            if (flightRuntime == null && !value) return
            ensureFlight().waterSettled = value
        }

    var constructionProgress: Float
        get() = builderRuntime?.constructionProgress ?: 1f
        set(value) {
            if (builderRuntime == null && value == 1f) return
            ensureBuilder().constructionProgress = value
        }

    var constructionElapsed: Float
        get() = builderRuntime?.constructionElapsed ?: 0f
        set(value) {
            if (builderRuntime == null && value == 0f) return
            ensureBuilder().constructionElapsed = value
        }

    var constructionRetryTime: Int
        get() = builderRuntime?.constructionRetryTime ?: -9999
        set(value) {
            if (builderRuntime == null && value == -9999) return
            ensureBuilder().constructionRetryTime = value
        }

    var constructionPreparation: Float
        get() = builderRuntime?.constructionPreparation ?: 0f
        set(value) {
            if (builderRuntime == null && value == 0f) return
            ensureBuilder().constructionPreparation = value
        }

    var constructionWorking: Boolean
        get() = builderRuntime?.constructionWorking ?: false
        set(value) {
            if (builderRuntime == null && !value) return
            ensureBuilder().constructionWorking = value
        }

    var nanoHeading: Double?
        get() = builderRuntime?.nanoHeading
        set(value) {
            if (builderRuntime == null && value == null) return
            ensureBuilder().nanoHeading = value
        }

    var previousWorkTargetActive: Boolean
        get() = builderRuntime?.previousWorkTargetActive ?: false
        set(value) {
            if (builderRuntime == null && !value) return
            ensureBuilder().previousWorkTargetActive = value
        }

    var repairScanElapsed: Float
        get() = builderRuntime?.repairScanElapsed ?: 0f
        set(value) {
            if (builderRuntime == null && value == 0f) return
            ensureBuilder().repairScanElapsed = value
        }

    var reclaimed: Boolean
        get() = builderRuntime?.reclaimed ?: false
        set(value) {
            if (builderRuntime == null && !value) return
            ensureBuilder().reclaimed = value
        }

    var incomeElapsed: Float
        get() = builderRuntime?.incomeElapsed ?: 0f
        set(value) {
            if (builderRuntime == null && value == 0f) return
            ensureBuilder().incomeElapsed = value
        }

    var productionSide: Boolean
        get() = builderRuntime?.productionSide ?: false
        set(value) {
            if (builderRuntime == null && !value) return
            ensureBuilder().productionSide = value
        }

    var factoryRally: Position?
        get() = builderRuntime?.factoryRally
        set(value) {
            if (builderRuntime == null && value == null) return
            ensureBuilder().factoryRally = value
        }

    var attachment: AttachmentBinding?
        get() = attachmentRuntime?.attachment
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().attachment = value
        }

    var sandboxPreservesPositiveAttachmentHealth: Boolean
        get() = attachmentRuntime?.sandboxPreservesPositiveAttachmentHealth ?: false
        set(value) {
            if (attachmentRuntime == null && !value) return
            ensureAttachment().sandboxPreservesPositiveAttachmentHealth = value
        }

    var attachmentIds: Map<Int, String>
        get() = attachmentRuntime?.attachmentIds ?: emptyMap()
        set(value) {
            if (attachmentRuntime == null && value.isEmpty()) return
            ensureAttachment().attachmentIds = value
        }

    var attachmentOffsets: Map<Int, Position>
        get() = attachmentRuntime?.attachmentOffsets ?: emptyMap()
        set(value) {
            if (attachmentRuntime == null && value.isEmpty()) return
            ensureAttachment().attachmentOffsets = value
        }

    var openingFallSpeed: Float
        get() = attachmentRuntime?.openingFallSpeed ?: 0f
        set(value) {
            if (attachmentRuntime == null && value == 0f) return
            ensureAttachment().openingFallSpeed = value
        }

    var selectedAttachmentSlot: Int?
        get() = attachmentRuntime?.selectedAttachmentSlot
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().selectedAttachmentSlot = value
        }

    var attachmentMoveSpeed: Double?
        get() = attachmentRuntime?.attachmentMoveSpeed
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().attachmentMoveSpeed = value
        }

    var attachmentOrder: AttachmentOrder?
        get() = attachmentRuntime?.attachmentOrder
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().attachmentOrder = value
        }

    var attachmentCooldown: Float
        get() = attachmentRuntime?.attachmentCooldown ?: 0f
        set(value) {
            if (attachmentRuntime == null && value == 0f) return
            ensureAttachment().attachmentCooldown = value
        }

    var attachmentAutomaticCooldown: Float
        get() = attachmentRuntime?.attachmentAutomaticCooldown ?: 0f
        set(value) {
            if (attachmentRuntime == null && value == 0f) return
            ensureAttachment().attachmentAutomaticCooldown = value
        }

    var attachmentLaserExhausted: Boolean
        get() = attachmentRuntime?.attachmentLaserExhausted ?: false
        set(value) {
            if (attachmentRuntime == null && !value) return
            ensureAttachment().attachmentLaserExhausted = value
        }

    var attachmentInterceptor: AttachmentInterceptorState
        get() = attachmentRuntime?.attachmentInterceptor ?: AttachmentRuntime.DEFAULT_INTERCEPTOR
        set(value) {
            if (attachmentRuntime == null && value == AttachmentRuntime.DEFAULT_INTERCEPTOR) return
            ensureAttachment().attachmentInterceptor = value
        }

    var blinkRequest: Position?
        get() = attachmentRuntime?.blinkRequest
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().blinkRequest = value
        }

    var blinkCooldownUntil: Double
        get() = attachmentRuntime?.blinkCooldownUntil ?: 0.0
        set(value) {
            if (attachmentRuntime == null && value == 0.0) return
            ensureAttachment().blinkCooldownUntil = value
        }

    var blinkUnlocked: Boolean
        get() = attachmentRuntime?.blinkUnlocked ?: false
        set(value) {
            if (attachmentRuntime == null && !value) return
            ensureAttachment().blinkUnlocked = value
        }

    var spiderBlink: SpiderBlink?
        get() = attachmentRuntime?.spiderBlink
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().spiderBlink = value
        }

    val productionOrigin: ProducedOrigin?
        get() = specialRuntime?.productionOrigin

    val scoutOrigin: ScoutOrigin?
        get() = specialRuntime?.scoutOrigin

    var carriedBy: String?
        get() = specialRuntime?.carriedBy
        set(value) {
            if (specialRuntime == null && value == null) return
            ensureSpecial().carriedBy = value
        }

    var transportState: TransportState?
        get() = specialRuntime?.transportState
        set(value) {
            if (specialRuntime == null && value == null) return
            ensureSpecial().transportState = value
        }

    var transportExit: TransportExitObservation?
        get() = specialRuntime?.transportExit
        set(value) {
            if (specialRuntime == null && value == null) return
            ensureSpecial().transportExit = value
        }

    var nativeTransportPlacement: Boolean
        get() = specialRuntime?.nativeTransportPlacement ?: false
        set(value) {
            if (specialRuntime == null && !value) return
            ensureSpecial().nativeTransportPlacement = value
        }

    var customActionState: CustomActionState
        get() = specialRuntime?.customActionState ?: SpecialSystemsRuntime.DEFAULT_CUSTOM_ACTION
        set(value) {
            if (specialRuntime == null && value == SpecialSystemsRuntime.DEFAULT_CUSTOM_ACTION) return
            ensureSpecial().customActionState = value
        }

    var ordnance: OrdnanceState
        get() = specialRuntime?.ordnance ?: SpecialSystemsRuntime.DEFAULT_ORDNANCE
        set(value) {
            if (specialRuntime == null && value == SpecialSystemsRuntime.DEFAULT_ORDNANCE) return
            ensureSpecial().ordnance = value
        }

    var pointDefense: MutablePointDefense?
        get() = specialRuntime?.pointDefense
        set(value) {
            if (specialRuntime == null && value == null) return
            ensureSpecial().pointDefense = value
        }

    var shield: Float
        get() = specialRuntime?.shield ?: 0f
        set(value) {
            if (specialRuntime == null && value == 0f) return
            ensureSpecial().shield = value
        }

    var shieldDisplayDamage: Float
        get() = specialRuntime?.shieldDisplayDamage ?: 0f
        set(value) {
            if (specialRuntime == null && value == 0f) return
            ensureSpecial().shieldDisplayDamage = value
        }

    var energy: Float
        get() = specialRuntime?.energy ?: 0f
        set(value) {
            if (specialRuntime == null && value == 0f) return
            ensureSpecial().energy = value
        }

    var energyRecharging: Boolean
        get() = specialRuntime?.energyRecharging ?: false
        set(value) {
            if (specialRuntime == null && !value) return
            ensureSpecial().energyRecharging = value
        }

    var mechState: MechState?
        get() = specialRuntime?.mechState
        set(value) {
            if (specialRuntime == null && value == null) return
            ensureSpecial().mechState = value
        }

    var destroyedWithoutHealth: Boolean
        get() = specialRuntime?.destroyedWithoutHealth ?: false
        set(value) {
            if (specialRuntime == null && !value) return
            ensureSpecial().destroyedWithoutHealth = value
        }
    val immortalTarget: Boolean get() = specialRuntime?.immortalTarget ?: false
    val exhibitionPedestal: Boolean get() = specialRuntime?.exhibitionPedestal ?: false
    val pacifistShowcase: Boolean get() = specialRuntime?.pacifistShowcase ?: false
    val exhibitionHoldPosition: Boolean get() = specialRuntime?.exhibitionHoldPosition ?: false
    val exhibitionKeepAlive: Boolean get() = specialRuntime?.exhibitionKeepAlive ?: false
    val moveTarget: Position? get() = nav.moveTarget
    val motionContract: MotionContract? get() = nav.motionContract
    val nearestMoveTarget: Position? get() = nav.nearestMoveTarget
    val nearestMoveIsGroup: Boolean get() = nav.nearestMoveIsGroup
    val moveArrival: MoveArrival? get() = nav.moveArrival
    val pathPoints: List<Position> get() = nav.pathPoints
    val originMoveId: String? get() = nav.originMoveId
    val originAtStep: Long? get() = nav.originAtStep
    val lastPlannedKnowledgeRevision: Long get() = nav.lastPlannedKnowledgeRevision
    val lastPlannedBuildingRevision: Long get() = nav.lastPlannedBuildingRevision
    val nearTargetTime: Double get() = nav.nearTargetTime
    val routeContinuation: RouteContinuation? get() = nav.routeContinuation
    val stalledRouteTicks: Long get() = nav.stalledRouteTicks
    val hardContactLimitedTicks: Long get() = nav.hardContactLimitedTicks
    val routeTranslationClipped: Boolean get() = nav.routeTranslationClipped
    val followsManeuverRoute: Boolean get() = nav.followsManeuverRoute
    val maneuverTurnWaypoint: Position? get() = nav.maneuverTurnWaypoint
    val lastManeuverContactRepair: Long? get() = nav.lastManeuverContactRepair
    val routeOccupantIds: List<String> get() = nav.routeOccupantIds
    val passageEntry: PassageEntry? get() = nav.passageEntry
    val indexedLandingBody: LandingOccupancy.IndexedBody? get() = nav.indexedLandingBody
    val landingMember: LandingMember? get() = nav.landingMember
    val adoptedRouteRevision: Long get() = nav.adoptedRouteRevision
    val localProgressTime: Double get() = _localProgressTime
    val lastAvoidHeadingDeg: Double? get() = _lastAvoidHeadingDeg
    val movementRequested: Boolean get() = _movementRequested
    val terrainCorrectionTime: Double get() = nav.terrainCorrectionTime
    val terrainClearSteps: Int get() = nav.terrainClearSteps
    val terrainOnlyStall: Boolean get() = nav.terrainOnlyStall
    val optimisticSteerTarget: Position? get() = nav.optimisticSteerTarget
    val cohortEscortYielding: Boolean get() = nav.cohortEscortYielding
    val repairBackoffStep: Long get() = nav.repairBackoffStep
    val repairConsecutiveFailures: Int get() = nav.repairConsecutiveFailures
    val singleNodePathCount: Byte get() = nav.requestAudit.singleNodePathCount
    val logicalRequestX: Float? get() = nav.requestAudit.logicalRequestX
    val logicalRequestY: Float? get() = nav.requestAudit.logicalRequestY
    val pendingPathNodeCounts: List<Int> get() = nav.requestAudit.pendingPathNodeCounts
    val consumedPathNodeCounts: List<Int> get() = nav.requestAudit.consumedPathNodeCounts
    val qBeforeDispatch: Byte get() = nav.requestAudit.qBeforeDispatch
    val producerId: String? get() = productionOrigin?.producerId
    val reversing: Boolean get() = mechState?.reversing ?: bodyReversing
    val alive: Boolean get() = !destroyedWithoutHealth && (deathPending || health == null || checkNotNull(health) > 0.0)
    val tasks: List<UnitTask> get() = taskQueue.tasks
    val headTask: UnitTask? get() = taskQueue.head
    val secondTask: UnitTask? get() = taskQueue.second
    var primaryCombatTargetId: String?
        get() = if (namedWeaponSlots != null) sharedWeaponTargetId else combat?.targetId
        set(value) {
            if (namedWeaponSlots != null) sharedWeaponTargetId = value else combat?.targetId = value
        }
    fun clearWeaponTargets() {
        sharedWeaponTargetId = null
        val slots = namedWeaponSlots
        if (slots != null) {
            for (i in slots.indices) {
                val state = slots[i]
                state.targetId = null
                state.aimReady = false
            }
        } else {
            val state = combat
            if (state != null) {
                state.targetId = null
                state.aimReady = false
            }
        }
    }

    inline fun updateNavigation(transform: (UnitNavigationState) -> UnitNavigationState) {
        val next = transform(nav)
        if (next !== nav) nav = next
    }

    /** End the command while preserving linear/angular speed for the existing coasting rule. */
    fun cancelRoute(clearRequested: Boolean = false) {
        nav = nav.cancelRoute()
        _localProgressTime = 0.0
        _lastAvoidHeadingDeg = null
        if (clearRequested) _movementRequested = false
        movementState = if (speed != 0.0) MovementState.DECELERATING else MovementState.IDLE
    }

    /** No usable physical route; a still-active logical approach may remain. */
    fun pauseRoute() {
        nav = nav.pauseRoute()
        _localProgressTime = 0.0
        _lastAvoidHeadingDeg = null
        movementState = if (speed != 0.0) MovementState.DECELERATING else MovementState.IDLE
    }

    /** Replanning and repair preserve command identity, completion time and terrain history. */
    fun adoptRoute(
        points: List<Position>,
        logicalTarget: Position,
        knowledgeRevision: Long,
        buildingRevision: Long = -1L,
        occupantIds: List<String> = emptyList(),
        repairReset: Boolean = false,
    ) {
        nav = nav.adoptTrackedRoute(
            points = points,
            logicalTarget = logicalTarget,
            knowledgeRevision = knowledgeRevision,
            buildingRevision = buildingRevision,
            occupantIds = occupantIds,
            repairReset = repairReset,
        )
        _localProgressTime = 0.0
        _lastAvoidHeadingDeg = null
        movementState = MovementState.MOVING
    }

    fun advanceLocalProgress(delta: Double) {
        _localProgressTime += delta
    }

    fun resetLocalProgress(clearAvoidHeading: Boolean = false) {
        _localProgressTime = 0.0
        if (clearAvoidHeading) _lastAvoidHeadingDeg = null
    }

    fun recordAvoidHeading(headingDeg: Double?) {
        _lastAvoidHeadingDeg = headingDeg
    }

    fun requestMovement(target: Position) {
        _movementRequested = true
        val updated = nav.requestAudit.recordLogicalTarget(target)
        if (updated !== nav.requestAudit) nav = nav.copy(requestAudit = updated)
    }

    fun beginMovementStep(): Boolean {
        val previous = _movementRequested
        _movementRequested = false
        return previous
    }

    fun clearMovementRequested() {
        _movementRequested = false
    }

    fun snapshotDispatchWindow() {
        val updated = nav.requestAudit.snapshotDispatchWindow()
        if (updated !== nav.requestAudit) nav = nav.copy(requestAudit = updated)
    }

    /** Count each real acceptance only after this worker's activity dispatch. */
    fun finishMovementRequest() {
        val updated = nav.requestAudit.finishMovementStep(_movementRequested)
        if (updated !== nav.requestAudit) nav = nav.copy(requestAudit = updated)
    }

    fun clearMoveOrigin() {
        nav = nav.clearMoveOrigin()
        _localProgressTime = 0.0
        _lastAvoidHeadingDeg = null
    }
}

internal data class ManualAttackCommand(val targetUnitId: String, val actionId: String, val atStep: Long?)

internal data class BomberApproach(val angle: Float, val breakingAway: Boolean)

internal data class MutableCombat(var turretHeading: Double, var angularVelocity: Double = 0.0,
    var cooldown: Double = 0.0, var targetId: String? = null, var offset: Position = Position(0.0, 0.0),
    var randomCounter: Int = 0, var idleBaseHeading: Double = turretHeading,
    var idleTimer: Float = 0f, var idleOffset: Double = 0.0, var idleDirection: Int = -1,
    var idleReached: Boolean = false, var idleHold: Float = 0f, var oddShot: Boolean = false,
    var patrolSearchTimer: Float = 0f, var patrolDispatchTimer: Float = 0f,
    var warmup: Double = 0.0, var aimReady: Boolean = false)

internal data class MutableProjectile(val objectId: Long, val sourceUnitId: String, var targetUnitId: String?,
    var position: Position, var heading: Double, var remainingLife: Double, var offset: Position,
    val scatter: Float, var speed: Double, val damage: Double, var height: Double = 0.0,
    var age: Float = 0f, var deflectionHealth: Float = 1f, var intercepted: Boolean = false,
    val instant: Boolean = false, val nonDeflectable: Boolean = false,
    val ground: GroundShot? = null, var verticalSpeed: Float = 0f, var groundDistanceSquared: Float? = null,
    val missile: NativeMissileProfile? = null, var missileReachedApex: Boolean = false, var missileRawAz: Float = 0f,
    var expansion: AreaExpansion? = null, val sourceWeaponName: String? = null,
    val nuclearTarget: Position? = null,
    val acceleration: com.rustedwarfare.reforge.core.content.LinearProjectileAcceleration? = null,
    val splash: com.rustedwarfare.reforge.core.content.OrdinarySplashProfile? = null,
    val retargetOnDeath: Boolean = false,
    val ballistic: CustomBallisticProfile? = null, var ballisticReachedApex: Boolean = false, var ballisticRawAz: Float = 0f,
    val appearance: ProjectileAppearance = ProjectileAppearance.STANDARD,
    val lightning: Boolean = false, var hitApplied: Boolean = false, val lightningSegment: LightningSegment? = null,
    val damageModifiers: com.rustedwarfare.reforge.core.content.ProjectileDamageModifiers =
        com.rustedwarfare.reforge.core.content.ProjectileDamageModifiers(),
    val beam: Boolean = false, var beamSegment: BeamSegment? = null,
    val alwaysVisibleInFog: Boolean = false, var revealFogPending: Boolean = nuclearTarget != null,
    val nukeTagged: Boolean = false, var interception: InterceptionCourse? = null,
    val scoutPayload: ScoutPayload? = null,
    val sourceOwnerId: String? = null,
    val attachmentRetargetMount: AttachmentRetargetMount? = null,
    val steering: com.rustedwarfare.reforge.core.content.ProjectileSteering? = null,
    val endOfLife: com.rustedwarfare.reforge.core.content.ProjectileProfile? = null,
    val derivedOnExpiry: Boolean = false,
    val hitSound: com.rustedwarfare.reforge.core.content.FireSoundProfile? = null,
    val laserEffect: Boolean = false,
    val instantReuseLast: Boolean = false,
    var alive: Boolean = true,
    var countedAsInFlightNuke: Boolean = false)

internal data class AttachmentRetargetMount(val index: Int,
    val weapon: com.rustedwarfare.reforge.core.content.NamedWeaponDefinition)

internal data class ScoutPayload(
    val target: Position,
    val stage: ScoutPayloadStage,
    val payloadUnitTypeId: String = com.rustedwarfare.reforge.core.content.ScoutBotRules.LAND,
)

internal data class AreaExpansion(val profile: DeathExplosionProfile, var remaining: Float,
    var radius: Float = 0f, val hitUnitIds: MutableSet<String> = linkedSetOf())

internal data class GroundShot(val x: Float, val y: Float, val height: Float, val profile: GroundProjectileProfile)

internal data class MutablePointDefense(var energy: Float, var exhausted: Boolean = false)

internal fun <T> immutable(values: Collection<T>): List<T> =
    Collections.unmodifiableList(ArrayList(values))

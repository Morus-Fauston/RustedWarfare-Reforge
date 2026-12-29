package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.navigation.*
import java.util.Collections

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
    val message: String? = null,
    val messageZh: String? = null,
)

/**
 * Immutable read-only projection of a sub-world's active [com.rustedwarfare.reforge.core.content.PlayableZoneMask]
 * exposed on [PlayerObservation] (`ADR-031 §2` / `ENG-P039-005`).
 *
 * `null` on standard full-open rectangular maps with empty `initialZones`.
 */
class PlayableZoneObservation internal constructor(
    val widthTiles: Int,
    val heightTiles: Int,
    private val activeMask: BooleanArray,
    val activeMinCol: Int,
    val activeMinRow: Int,
    val activeMaxCol: Int,
    val activeMaxRow: Int,
    val revision: Long,
    val isFullOpen: Boolean,
) {
    val cellCount: Int get() = activeMask.size

    fun isPlayableCell(col: Int, row: Int): Boolean {
        if (col !in 0 until widthTiles || row !in 0 until heightTiles) return false
        return activeMask[row * widthTiles + col]
    }

    fun isPlayableIndex(index: Int): Boolean = index in activeMask.indices && activeMask[index]

    fun activeWorldMinX(tileWidth: Int): Double = activeMinCol.toDouble() * tileWidth
    fun activeWorldMinY(tileHeight: Int): Double = activeMinRow.toDouble() * tileHeight
    fun activeWorldMaxX(tileWidth: Int): Double = (activeMaxCol + 1).toDouble() * tileWidth
    fun activeWorldMaxY(tileHeight: Int): Double = (activeMaxRow + 1).toDouble() * tileHeight

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is PlayableZoneObservation &&
                widthTiles == other.widthTiles &&
                heightTiles == other.heightTiles &&
                revision == other.revision &&
                activeMinCol == other.activeMinCol &&
                activeMinRow == other.activeMinRow &&
                activeMaxCol == other.activeMaxCol &&
                activeMaxRow == other.activeMaxRow &&
                isFullOpen == other.isFullOpen &&
                activeMask.contentEquals(other.activeMask)
            )

    override fun hashCode(): Int {
        var result = widthTiles
        result = 31 * result + heightTiles
        result = 31 * result + revision.hashCode()
        result = 31 * result + activeMask.contentHashCode()
        return result
    }
}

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

data class VisibleUnitWeapon(val unitId: String, val weaponName: String, val turretHeading: Double,
    val pivot: Position, val muzzle: Position, val cooldown: Double?,
    val warmup: Double? = null, val targetUnitId: String? = null)

enum class CohortMissionKind {
    MOVE,
    ATTACK_MOVE,
    PATROL,
    RALLY_WAIT,
    FORMATION_DEPLOY,
}

enum class CohortMissionEventKind {
    RALLY_RELEASE_REQUESTED,
    RALLY_RELEASED,
}

data class CohortMissionEvent(
    val kind: CohortMissionEventKind,
    val missionId: Long,
    val ownerPlayerId: String,
    val stepIndex: Long,
    val rallyTier: RallyThresholdTier? = null,
    val releaseReason: RallyReleaseReason? = null,
    val arrivedCount: Int = 0,
    val effectiveCount: Int = 0,
    val missingShortfallCount: Int = 0,
)

data class CohortMissionSummary(
    val missionId: Long,
    val kind: CohortMissionKind,
    val activeMemberCount: Int,
    val arrivedCount: Int,
    val inTransitCount: Int,
    val currentLegIndex: Int = 0,
    val lapIndex: Int = 0,
    val rallyTier: RallyThresholdTier? = null,
    val rallyReleaseReason: RallyReleaseReason? = null,
    val decoupledCount: Int = 0,
    val unreachableCount: Int = 0,
    val engagedCount: Int = 0,
    val missingShortfallCount: Int = 0,
    val rallyAnchor: Position? = null,
    val effectiveMemberCount: Int = (activeMemberCount - unreachableCount).coerceAtLeast(0),
    val isFormationDeployment: Boolean = false,
)

data class CustomResourceObservation(
    val name: String,
    val label: String,
    val color: Int,
    val amount: Double,
    val roundDown: Boolean,
    val prefix: String,
)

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
    constructionBlueprints: List<ConstructionBlueprint> = emptyList(),
    destroyedBuildings: List<DestroyedBuildingRecord> = emptyList(),
    fogBuildingGhosts: List<FogBuildingGhost> = emptyList(),
    cohortMissions: List<CohortMissionSummary> = emptyList(),
    ownUnitCohortMissionIds: Map<String, Long> = emptyMap(),
    cohortMissionEvents: List<CohortMissionEvent> = emptyList(),
    val subWorldId: String = Scenario.DEFAULT_SUB_WORLD_ID,
    val playableZone: PlayableZoneObservation? = null,
    val tileDeltaRevision: Long = 0L,
    tileDeltas: List<TileCellDeltaObservation> = emptyList(),
    authoritativeMessages: List<AuthoritativeMessageObservation> = emptyList(),
    objectives: List<ObjectiveEntry> = emptyList(),
    alliedPlayerIds: Set<String> = emptySet(),
    forbiddenBuildTypes: Set<String> = emptySet(),
    worldTexts: List<WorldTextObservation> = emptyList(),
    screenTexts: List<ScreenTextObservation> = emptyList(),
    val stages: StageDirectory = StageDirectory.EMPTY,
    buttons: List<ButtonObservation> = emptyList(),
    displays: List<TacticalDisplay> = emptyList(),
    customResources: List<CustomResourceObservation> = emptyList(),
) {
    val tileDeltas: List<TileCellDeltaObservation> =
        if (tileDeltas.isEmpty()) emptyList() else immutable(tileDeltas)
    val authoritativeMessages: List<AuthoritativeMessageObservation> =
        if (authoritativeMessages.isEmpty()) emptyList() else immutable(authoritativeMessages)
    val objectives: List<ObjectiveEntry> =
        if (objectives.isEmpty()) emptyList() else immutable(objectives)
    val alliedPlayerIds: Set<String> =
        if (alliedPlayerIds.isEmpty()) emptySet() else Collections.unmodifiableSet(LinkedHashSet(alliedPlayerIds))
    val forbiddenBuildTypes: Set<String> =
        if (forbiddenBuildTypes.isEmpty()) emptySet() else Collections.unmodifiableSet(LinkedHashSet(forbiddenBuildTypes))
    val worldTexts: List<WorldTextObservation> =
        if (worldTexts.isEmpty()) emptyList() else immutable(worldTexts)
    val markers = if (displays.isEmpty()) emptyList() else immutable(displays.filter { it.shape != "text" })
    val unitTexts = if (displays.isEmpty()) emptyList() else immutable(displays.filter { it.shape == "text" })
    val buttons = if (buttons.isEmpty()) emptyList() else immutable(buttons)
    val customResources = if (customResources.isEmpty()) emptyList() else immutable(customResources)
    val screenTexts: List<ScreenTextObservation> =
        if (screenTexts.isEmpty()) emptyList() else immutable(screenTexts)
    val weapons: List<VisibleUnitWeapon> = immutable(weapons)
    val upgradeQueues: List<UpgradeQueueObservation> = immutable(upgradeQueues)
    val factoryQueues: List<FactoryQueueObservation> = immutable(factoryQueues)
    val units: List<UnitObservation> = immutable(units)
    val events: List<Event> = immutable(events)
    val actionResults: List<ActionResult> = immutable(actionResults)
    val projectiles: List<VisibleProjectile> = immutable(projectiles)
    val projectileEvents: List<VisibleProjectileEvent> = immutable(projectileEvents)
    val constructionBlueprints: List<ConstructionBlueprint> =
        if (constructionBlueprints.isEmpty()) ConstructionBlueprintPool.EMPTY_UNMODIFIABLE_BLUEPRINTS
        else immutable(constructionBlueprints)
    val destroyedBuildings: List<DestroyedBuildingRecord> =
        if (destroyedBuildings.isEmpty()) DestroyedBuildingLog.EMPTY_UNMODIFIABLE_RECORDS
        else immutable(destroyedBuildings)
    val fogBuildingGhosts: List<FogBuildingGhost> =
        if (fogBuildingGhosts.isEmpty()) FogBuildingGhostMemory.EMPTY_UNMODIFIABLE_GHOSTS
        else immutable(fogBuildingGhosts)
    val cohortMissions: List<CohortMissionSummary> =
        if (cohortMissions.isEmpty()) emptyList()
        else immutable(cohortMissions)
    val cohortMissionEvents: List<CohortMissionEvent> =
        if (cohortMissionEvents.isEmpty()) emptyList()
        else immutable(cohortMissionEvents)
    private val cohortMissionsById: Map<Long, CohortMissionSummary> =
        if (this.cohortMissions.isEmpty()) emptyMap()
        else HashMap<Long, CohortMissionSummary>(this.cohortMissions.size * 2).also { map ->
            for (i in 0 until this.cohortMissions.size) {
                val m = this.cohortMissions[i]
                map[m.missionId] = m
            }
        }
    private val ownUnitCohortMissionIds: Map<String, Long> =
        if (ownUnitCohortMissionIds.isEmpty()) emptyMap()
        else Collections.unmodifiableMap(LinkedHashMap(ownUnitCohortMissionIds))

    fun cohortMissionForUnit(unitId: String): CohortMissionSummary? {
        val missionId = ownUnitCohortMissionIds[unitId] ?: return null
        return cohortMissionsById[missionId]
    }

    fun cohortMissionsForSelection(unitIds: Collection<String>): List<CohortMissionSummary> {
        if (unitIds.isEmpty() || cohortMissions.isEmpty()) return emptyList()
        val seenIds = LinkedHashSet<Long>()
        val result = ArrayList<CohortMissionSummary>()
        for (uid in unitIds) {
            val mid = ownUnitCohortMissionIds[uid] ?: continue
            if (seenIds.add(mid)) {
                cohortMissionsById[mid]?.let { result.add(it) }
            }
        }
        return result
    }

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

    @Transient
    @Volatile
    private var cachedPlacementIndex: PlacementOccupancyIndex? = null

    private class PlacementOccupancyIndex(
        val defsRef: Map<String, com.rustedwarfare.reforge.core.content.UnitDefinition>,
        val visibleBuildingCells: HashSet<Long>,
        val queuedBuildCellsByBuilder: HashMap<Long, ArrayList<String>>,
        val ownBlueprintCells: HashSet<Long>,
    )

    private fun packPlacementCell(col: Int, row: Int): Long =
        (col.toLong() shl 32) or (row.toLong() and 0xffffffffL)

    private fun resolvePlacementIndex(
        wTiles: Int,
        hTiles: Int,
        tw: Int,
        th: Int,
        unitDefinitions: Map<String, com.rustedwarfare.reforge.core.content.UnitDefinition>,
    ): PlacementOccupancyIndex {
        cachedPlacementIndex?.let { existing ->
            if (existing.defsRef === unitDefinitions) return existing
        }
        val buildingCells = HashSet<Long>(64)
        val queuedByCell = HashMap<Long, ArrayList<String>>(16)
        val blueprintCells = HashSet<Long>(32)

        fun addFootprintCells(
            point: Position,
            building: com.rustedwarfare.reforge.core.content.BuildingProfile,
            target: HashSet<Long>,
        ) {
            val cells = try {
                ConstructionPlacement.footprint(wTiles, hTiles, tw, th, point, building.placementFootprint, building.anchor).cells
            } catch (_: IllegalArgumentException) {
                return
            }
            for (i in 0 until cells.size) {
                val c = cells[i]
                target.add(packPlacementCell(c.first, c.second))
            }
        }

        for (ui in 0 until units.size) {
            val unit = units[ui]
            if (!unit.alive) continue
            val bld = unitDefinitions[unit.typeId]?.building
            if (bld != null) {
                addFootprintCells(unit.position, bld, buildingCells)
            }
            if (unit.ownerPlayerId == playerId) {
                val tasks = unit.tasks
                for (ti in 0 until tasks.size) {
                    val task = tasks[ti]
                    if (task.kind != UnitTaskKind.BUILD) continue
                    val qType = task.buildingTypeId ?: continue
                    val qBuilding = unitDefinitions[qType]?.building ?: continue
                    val qPos = task.snappedBuildPosition(unitDefinitions) ?: task.target ?: continue
                    val qCells = try {
                        ConstructionPlacement.footprint(wTiles, hTiles, tw, th, qPos, qBuilding.placementFootprint, qBuilding.anchor).cells
                    } catch (_: IllegalArgumentException) {
                        continue
                    }
                    for (ci in 0 until qCells.size) {
                        val c = qCells[ci]
                        val key = packPlacementCell(c.first, c.second)
                        val owners = queuedByCell.getOrPut(key) { ArrayList(2) }
                        if (unit.unitId !in owners) owners.add(unit.unitId)
                    }
                }
            }
        }

        for (bi in 0 until constructionBlueprints.size) {
            val bp = constructionBlueprints[bi]
            if (bp.ownerPlayerId != playerId) continue
            val desiredDef = unitDefinitions[bp.desiredTypeId]
            val rootDef = unitDefinitions[bp.rootTypeId]
            desiredDef?.building?.let { addFootprintCells(bp.position, it, blueprintCells) }
            if (rootDef !== desiredDef) {
                rootDef?.building?.let { addFootprintCells(bp.position, it, blueprintCells) }
            }
        }

        return PlacementOccupancyIndex(unitDefinitions, buildingCells, queuedByCell, blueprintCells).also {
            cachedPlacementIndex = it
        }
    }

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
        val pz = playableZone
        for ((col, row) in candidate) {
            if (col !in 0 until wTiles || row !in 0 until hTiles) {
                blocked = true
                continue
            }
            if (pz != null && !pz.isFullOpen && !pz.isPlayableCell(col, row)) {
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
        if (!blocked && candidate.isNotEmpty()) {
            val idx = resolvePlacementIndex(wTiles, hTiles, tw, th, unitDefinitions)
            if (idx.visibleBuildingCells.isNotEmpty()) {
                for (ci in 0 until candidate.size) {
                    val c = candidate[ci]
                    if (packPlacementCell(c.first, c.second) in idx.visibleBuildingCells) {
                        blocked = true
                        break
                    }
                }
            }
            if (!blocked && checkQueuedSelfOverlap && idx.queuedBuildCellsByBuilder.isNotEmpty()) {
                outerQueued@ for (ci in 0 until candidate.size) {
                    val c = candidate[ci]
                    val builders = idx.queuedBuildCellsByBuilder[packPlacementCell(c.first, c.second)] ?: continue
                    if (!replacingConstructorQueue) {
                        blocked = true
                        break@outerQueued
                    }
                    for (bi in 0 until builders.size) {
                        if (builders[bi] !in constructorUnitIds) {
                            blocked = true
                            break@outerQueued
                        }
                    }
                }
            }
            if (!blocked && checkQueuedSelfOverlap && idx.ownBlueprintCells.isNotEmpty()) {
                for (ci in 0 until candidate.size) {
                    val c = candidate[ci]
                    if (packPlacementCell(c.first, c.second) in idx.ownBlueprintCells) {
                        blocked = true
                        break
                    }
                }
            }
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
        val denial = PlacementRuleEvaluator.preview(this, unitDefinitions, definition, position)
        return CoreConstructionPreview(
            message = denial?.message, messageZh = denial?.messageZh,
            typeId = typeId,
            position = position,
            state = when {
                blocked || denial != null -> ConstructionPreviewState.BLOCKED
                unknown -> ConstructionPreviewState.UNEXPLORED
                else -> ConstructionPreviewState.CLEAR
            },
            cells = Collections.unmodifiableList(candidate),
        )
    }
}

data class TacticalDisplay(
    val id: String,
    val unitId: String?,
    val position: Position,
    val width: Double,
    val height: Double,
    val shape: String,
    val color: Int,
    val pulse: Boolean,
    val offscreen: Boolean,
    val minimap: String,
    val spans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>,
    val offsetY: Double,
    val expires: Long?,
)

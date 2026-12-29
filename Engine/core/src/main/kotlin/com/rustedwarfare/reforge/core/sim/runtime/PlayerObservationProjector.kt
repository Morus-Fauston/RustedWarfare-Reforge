package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.knowledge.CellKnowledge
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.navigation.*
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.units.*

/** One player's authorization rules and public history, independent of authoritative state ownership. */
internal class PlayerObservationProjector(
    world: WorldHandle,
    scenario: Scenario,
    private val playerId: String,
    /**
     * Strictly `true` ONLY when constructed by [WorldObservationBuilder.observeSpectatorFullMap]
     * after passing the `ADR-015` pure all-AI / finished-match gate (`ENG-P024-009`).
     * Allows read-only inspection of any visible participant's factory and upgrade queues.
     */
    private val spectatorIncludeAllQueues: Boolean = false,
    private val subWorldId: String = Scenario.DEFAULT_SUB_WORLD_ID,
    private val filterBySubWorld: Boolean = false,
) {
    internal val bakedTileDeltaRevision: Long = scenario.map.tileDeltaRevision
    private val scenarioHasFog: Boolean = scenario.automaticVision != null
    private val worldId = world.id
    private val scenarioId = scenario.scenarioId
    private val commandControl = scenario.players.firstOrNull { it.playerId == playerId }?.control?.isCommandCapable == true
    private val factoryTypes = scenario.unitDefinitions.filterValues { it.production != null }.keys.toSet()
    private val upgradeTypes = scenario.unitDefinitions.filterValues { it.upgrades != null }.keys.toSet()
    private val map = scenario.map
    private val widthTiles = scenario.map.widthTiles
    private val heightTiles = scenario.map.heightTiles
    private val tileWidth = scenario.map.tileWidth
    private val tileHeight = scenario.map.tileHeight
    private val staticKnownOpenMask: IntArray = sharedStaticKnownOpenMask(
        if (scenario.map.playableZoneMask != null && !scenario.map.playableZoneMask.isFullOpen) {
            scenario.map.withPlayableZoneMask(null)
        } else {
            scenario.map
        },
    )
    private val projectileProjection = ProjectileProjection()
    private var cachedObservation: CachedPlayerObservation? = null
    private var cachedExtrasSignature: Long = Long.MIN_VALUE
    private var cachedTerrainMask: CachedTerrainMask? = null
    internal var cacheHits: Long = 0L
        private set
    internal var fullProjections: Long = 0L
        private set

    private data class CachedTerrainMask(
        val noFog: Boolean,
        val knowledge: KnowledgeSnapshot?,
        val knowledgeRevision: Long,
        val terrainRevision: Long,
        val buildings: BuildingKnowledge?,
        val buildingRevision: Long,
        val playableZoneRevision: Long,
        val mask: PlayerAuthorizedTerrainMask,
    )

    private data class PlayerObservationKey(
        val step: Long,
        val time: Double,
        val epoch: Long?,
        val knowledgeRevision: Long?,
        val buildingRevision: Long,
        val actionRevision: Long,
        val blueprintRevision: Long,
        val destroyedBuildingRevision: Long,
        val fogBuildingGhostRevision: Long,
        val cohortMissionRevision: Long,
        val playableZoneRevision: Long,
        val extras: PlayerObservationProjectorExtras.ProjectedExtras,
        val worldTexts: List<WorldTextObservation>,
        val units: List<UnitObservation>,
        val events: List<Event>,
        val results: List<ActionResult>,
        val projectiles: List<VisibleProjectile>,
        val projectileEvents: List<VisibleProjectileEvent>,
        val balance: Long?,
        val factoryQueues: List<FactoryQueueObservation>,
        val upgradeQueues: List<UpgradeQueueObservation>,
        val credits: Double?,
        val weapons: List<VisibleUnitWeapon>,
        val matchOutcome: MatchOutcomeObservation?,
        val constructionBlueprints: List<ConstructionBlueprint>,
        val destroyedBuildings: List<DestroyedBuildingRecord>,
        val fogBuildingGhosts: List<FogBuildingGhost>,
        val cohortMissions: List<CohortMissionSummary>,
        val ownUnitCohortMissionIds: Map<String, Long>,
        val cohortMissionEvents: List<CohortMissionEvent>,
    )

    private data class CachedPlayerObservation(
        val key: PlayerObservationKey,
        val observation: PlayerObservation,
        val revision: Long,
        val source: Observation,
        val committed: Observation?,
        val rawMatchOutcome: MatchOutcomeObservation?,
    )

    fun cachedIfUnchanged(
        observation: Observation,
        committed: Observation?,
        hasVision: Boolean,
        visionEpoch: Long,
        hasKnowledge: Boolean,
        knowledgeRevision: Long,
        buildingRevision: Long,
        actionRevision: Long,
        blueprintRevision: Long,
        destroyedBuildingRevision: Long,
        fogBuildingGhostRevision: Long = 0L,
        cohortMissionRevision: Long = 0L,
        playableZoneRevision: Long = -1L,
        extrasSignature: Long = 0L,
    ): PlayerObservation? {
        val cached = cachedObservation ?: return null
        if (cachedExtrasSignature != extrasSignature || cached.key.extras.displays.isNotEmpty()) return null
        val keyEpoch = cached.key.epoch
        val keyKnowledgeRev = cached.key.knowledgeRevision
        val epochMatches = if (hasVision) (keyEpoch != null && keyEpoch == visionEpoch) else (keyEpoch == null)
        val knowledgeMatches = if (hasKnowledge) (keyKnowledgeRev != null && keyKnowledgeRev == knowledgeRevision) else (keyKnowledgeRev == null)
        if (cached.source === observation &&
            cached.committed === committed &&
            epochMatches &&
            knowledgeMatches &&
            cached.key.buildingRevision == buildingRevision &&
            cached.key.actionRevision == actionRevision &&
            cached.key.blueprintRevision == blueprintRevision &&
            cached.key.destroyedBuildingRevision == destroyedBuildingRevision &&
            cached.key.fogBuildingGhostRevision == fogBuildingGhostRevision &&
            cached.key.cohortMissionRevision == cohortMissionRevision &&
            cached.key.playableZoneRevision == playableZoneRevision &&
            cached.rawMatchOutcome == observation.matchOutcome
        ) {
            cacheHits++
            return cached.observation
        }
        return null
    }

    private fun isKnownCell(c: CellKnowledge): Boolean =
        c.visible || c.lastKnownBlocked != null || c.lastKnownGroundGid != null

    private fun packKnownCell(idx: Int, col: Int, row: Int, authorizedBuildings: BuildingKnowledge?): Int {
        val openBits = staticKnownOpenMask[idx]
        return if (authorizedBuildings != null && authorizedBuildings.containsCell(col, row)) {
            (openBits and PlayerAuthorizedTerrainMask.ALL_DYNAMIC_PASS_BITS.inv()) or
                PlayerAuthorizedTerrainMask.BIT_AUTHORIZED_BUILDING_CELL
        } else {
            openBits
        }
    }

    /**
     * Zero-boxing, dirty-chunk incremental terrain mask builder (`ENG-P023-002` H-05):
     * - Reuses `prev.mask` verbatim when neither `known` terrain facts nor `buildingRevision` changed;
     * - Patches only dirty 64-cell `KnowledgeCells` blocks and changed `BuildingKnowledge` cells on a cloned
     *   `IntArray`, eliminating 122,500 `Pair` allocations and 8x full-map static queries per revealed cell.
     */
    internal fun resolveAuthorizedTerrainMask(
        knowledge: KnowledgeSnapshot?,
        buildingRevision: Long,
        authorizedBuildings: BuildingKnowledge?,
        playableZoneMask: com.rustedwarfare.reforge.core.content.PlayableZoneMask? = null,
    ): PlayerAuthorizedTerrainMask {
        val noFog = knowledge == null
        val kRev = knowledge?.revision ?: -1L
        val tRev = knowledge?.terrainRevision ?: -1L
        val pzRev = playableZoneMask?.revision ?: -1L
        val prev = cachedTerrainMask
        if (prev != null && prev.noFog == noFog && prev.buildingRevision == buildingRevision && prev.playableZoneRevision == pzRev) {
            if (noFog || prev.knowledgeRevision == kRev || prev.terrainRevision == tRev) {
                return prev.mask
            }
        }

        if (prev != null && prev.noFog == noFog && prev.playableZoneRevision == pzRev) {
            if (noFog) {
                // Only `authorizedBuildings` changed under no-fog: COW-patch dirty 256-cell chunks only.
                val editor = prev.mask.cowEditor()
                patchBuildingCellsNoFog(editor, prev.buildings, authorizedBuildings)
                val built = editor.build()
                cachedTerrainMask = CachedTerrainMask(true, null, -1L, -1L, authorizedBuildings, buildingRevision, pzRev, built)
                return built
            }
            val prevKnowledge = prev.knowledge
            val curKnowledge = checkNotNull(knowledge)
            if (prevKnowledge != null &&
                prevKnowledge.worldId == curKnowledge.worldId &&
                prevKnowledge.playerId == curKnowledge.playerId &&
                prevKnowledge.width == curKnowledge.width &&
                prevKnowledge.height == curKnowledge.height
            ) {
                val editor = prev.mask.cowEditor()
                if (prevKnowledge !== curKnowledge && prev.knowledgeRevision != kRev) {
                    curKnowledge.forEachCellChangeFrom(prevKnowledge) { idx, cell ->
                        if (!isKnownCell(cell)) {
                            editor.set(idx, 0)
                        } else {
                            val col = idx % widthTiles
                            val row = idx / widthTiles
                            editor.set(idx, PlayableZoneRuntime.maskTerrainCellBits(packKnownCell(idx, col, row, authorizedBuildings), idx, playableZoneMask))
                        }
                    }
                }
                if (prev.buildingRevision != buildingRevision) {
                    patchBuildingCellsWithFog(editor, curKnowledge, prev.buildings, authorizedBuildings)
                }
                val built = editor.build()
                cachedTerrainMask = CachedTerrainMask(false, curKnowledge, kRev, tRev, authorizedBuildings, buildingRevision, pzRev, built)
                return built
            }
        }

        val built = if (noFog) {
            val base = staticKnownOpenMask.copyOf()
            PlayableZoneRuntime.applyMaskToTerrainArray(base, playableZoneMask)
            if (authorizedBuildings != null && authorizedBuildings.cells.isNotEmpty()) {
                for ((col, row) in authorizedBuildings.cells) {
                    if (col in 0 until widthTiles && row in 0 until heightTiles) {
                        val idx = row * widthTiles + col
                        base[idx] = (base[idx] and PlayerAuthorizedTerrainMask.ALL_DYNAMIC_PASS_BITS.inv()) or
                            PlayerAuthorizedTerrainMask.BIT_AUTHORIZED_BUILDING_CELL
                    }
                }
            }
            PlayerAuthorizedTerrainMask(widthTiles, heightTiles, base, tileWidth, tileHeight)
        } else {
            val editor = PlayerAuthorizedTerrainMask.empty(widthTiles, heightTiles, tileWidth, tileHeight).cowEditor()
            val cells = checkNotNull(knowledge).cells
            for (row in 0 until heightTiles) {
                val rowBase = row * widthTiles
                for (col in 0 until widthTiles) {
                    val idx = rowBase + col
                    if (!isKnownCell(cells[idx])) continue
                    editor.set(idx, PlayableZoneRuntime.maskTerrainCellBits(packKnownCell(idx, col, row, authorizedBuildings), idx, playableZoneMask))
                }
            }
            editor.build()
        }
        cachedTerrainMask = CachedTerrainMask(noFog, knowledge, kRev, tRev, authorizedBuildings, buildingRevision, pzRev, built)
        return built
    }

    private fun patchBuildingCellsNoFog(
        editor: PlayerAuthorizedTerrainMask.CowEditor,
        oldBuildings: BuildingKnowledge?,
        newBuildings: BuildingKnowledge?,
    ) {
        if (oldBuildings != null) {
            for ((col, row) in oldBuildings.cells) {
                if (col in 0 until widthTiles && row in 0 until heightTiles) {
                    if (newBuildings == null || !newBuildings.containsCell(col, row)) {
                        val idx = row * widthTiles + col
                        editor.set(idx, staticKnownOpenMask[idx])
                    }
                }
            }
        }
        if (newBuildings != null) {
            for ((col, row) in newBuildings.cells) {
                if (col in 0 until widthTiles && row in 0 until heightTiles) {
                    if (oldBuildings == null || !oldBuildings.containsCell(col, row)) {
                        val idx = row * widthTiles + col
                        editor.set(
                            idx,
                            (staticKnownOpenMask[idx] and PlayerAuthorizedTerrainMask.ALL_DYNAMIC_PASS_BITS.inv()) or
                                PlayerAuthorizedTerrainMask.BIT_AUTHORIZED_BUILDING_CELL,
                        )
                    }
                }
            }
        }
    }

    private fun patchBuildingCellsWithFog(
        editor: PlayerAuthorizedTerrainMask.CowEditor,
        knowledge: KnowledgeSnapshot,
        oldBuildings: BuildingKnowledge?,
        newBuildings: BuildingKnowledge?,
    ) {
        val cells = knowledge.cells
        if (oldBuildings != null) {
            for ((col, row) in oldBuildings.cells) {
                if (col in 0 until widthTiles && row in 0 until heightTiles) {
                    if (newBuildings == null || !newBuildings.containsCell(col, row)) {
                        val idx = row * widthTiles + col
                        editor.set(idx, if (isKnownCell(cells[idx])) staticKnownOpenMask[idx] else 0)
                    }
                }
            }
        }
        if (newBuildings != null) {
            for ((col, row) in newBuildings.cells) {
                if (col in 0 until widthTiles && row in 0 until heightTiles) {
                    if (oldBuildings == null || !oldBuildings.containsCell(col, row)) {
                        val idx = row * widthTiles + col
                        editor.set(
                            idx,
                            if (isKnownCell(cells[idx])) {
                                (staticKnownOpenMask[idx] and PlayerAuthorizedTerrainMask.ALL_DYNAMIC_PASS_BITS.inv()) or
                                    PlayerAuthorizedTerrainMask.BIT_AUTHORIZED_BUILDING_CELL
                            } else {
                                0
                            },
                        )
                    }
                }
            }
        }
    }

    internal fun isVisible(vision: VisionSnapshot?, position: Position): Boolean {
        if (vision == null) return true
        if (!MapBounds.contains(widthTiles.toDouble() * tileWidth, heightTiles.toDouble() * tileHeight, position, 0.0)) return false
        return vision.contains(MapBounds.cell(position.x, tileWidth, widthTiles), MapBounds.cell(position.y, tileHeight, heightTiles))
    }

    /**
     * Direct lightweight AI observation projection (`ENG-P026-005` / `ADR-022` / `ADR-019`).
     * Bypasses full-world UI `Observation` materialization (`weapons`, `projectiles`, `workers`,
     * `incomeStates`, unseen units, and redundant enemy `.copy(...)` allocations) while preserving
     * exact fog isolation, unit/event/result filtering, and incremental COW terrain masks.
     */
    private fun filterHiddenFogGhosts(
        vision: VisionSnapshot?,
        rememberedBuildings: List<FogBuildingGhost>,
        visibleIds: Set<String>,
        playableZoneMask: com.rustedwarfare.reforge.core.content.PlayableZoneMask?,
    ): List<FogBuildingGhost> {
        if (vision == null || rememberedBuildings.isEmpty()) return FogBuildingGhostMemory.EMPTY_UNMODIFIABLE_GHOSTS
        val activePz = playableZoneMask?.takeIf { !it.isFullOpen }
        var hidden: ArrayList<FogBuildingGhost>? = null
        for (i in 0 until rememberedBuildings.size) {
            val ghost = rememberedBuildings[i]
            if (activePz != null && !activePz.isPlayableWorldPoint(ghost.position.x, ghost.position.y, tileWidth, tileHeight)) continue
            if (ghost.buildingUnitId !in visibleIds && !isVisible(vision, ghost.position)) {
                (hidden ?: ArrayList<FogBuildingGhost>(rememberedBuildings.size).also { hidden = it }).add(ghost)
            }
        }
        return hidden?.let { Collections.unmodifiableList(it) } ?: FogBuildingGhostMemory.EMPTY_UNMODIFIABLE_GHOSTS
    }

    internal fun observeDirectForAi(
        stepIndex: Long,
        simulationTime: Double,
        hasAdvanced: Boolean,
        vision: VisionSnapshot?,
        knowledge: KnowledgeSnapshot?,
        buildingRevision: Long,
        authorizedBuildings: BuildingKnowledge?,
        visibleUnits: List<UnitObservation>,
        visibleIds: Set<String>,
        visibleById: Map<String, UnitObservation>,
        rawEvents: List<Event>,
        rawActionResults: List<ActionResult>,
        actionResultOwners: IdentityHashMap<ActionResult, String>,
        reclaimedOwners: Map<String, String>,
        balance: Long?,
        credits: Double?,
        factoryQueues: List<FactoryQueueObservation>,
        upgradeQueues: List<UpgradeQueueObservation>,
        matchOutcome: MatchOutcomeObservation?,
        ownBlueprints: List<ConstructionBlueprint>,
        ownDestroyed: List<DestroyedBuildingRecord>,
        rememberedBuildings: List<FogBuildingGhost> = FogBuildingGhostMemory.EMPTY_UNMODIFIABLE_GHOSTS,
        cohortMissions: List<CohortMissionSummary> = emptyList(),
        ownUnitCohortMissionIds: Map<String, Long> = emptyMap(),
        cohortMissionEvents: List<CohortMissionEvent> = emptyList(),
        playableZoneMask: com.rustedwarfare.reforge.core.content.PlayableZoneMask? = null,
    ): PlayerObservation {
        fun filterEvents(events: List<Event>): List<Event> {
            if (events.isEmpty()) return emptyList()
            var regular: ArrayList<Event>? = null
            var combat: ArrayList<Event>? = null
            for (i in 0 until events.size) {
                val event = events[i]
                val kind = event.kind
                val allowed = if (kind in GLOBAL_MATCH_EVENT_KINDS) {
                    true
                } else if (kind == "building-reclaimed") {
                    reclaimedOwners[event.unitId] == playerId
                } else if (kind in BLUEPRINT_OWNER_ONLY_EVENT_KINDS) {
                    ConstructionBlueprintPool.ownerOfBlueprintId(event.unitId) == playerId
                } else if (kind == DESTROYED_RECORD_ERASED_EVENT_KIND) {
                    DestroyedBuildingLog.ownerOfRecordId(event.unitId) == playerId
                } else {
                    val uid = event.unitId
                    uid != null && uid in visibleIds &&
                        (!(kind.startsWith("production-") || kind.startsWith("upgrade-") || kind.startsWith("unit-action-") ||
                            kind == "rally-set" || kind == "rally-cleared" ||
                            kind in OWNER_ONLY_EVENT_KINDS) ||
                            visibleById[uid]?.ownerPlayerId == playerId)
                }
                if (!allowed) continue
                if (kind in COMBAT_CANONICAL_EVENT_KINDS) {
                    val list = combat ?: ArrayList<Event>(4).also { combat = it }
                    list.add(event)
                } else {
                    val list = regular ?: ArrayList<Event>(4).also { regular = it }
                    list.add(event)
                }
            }
            val regList = regular
            val combList = combat
            if (regList == null && combList == null) return emptyList()
            if (combList == null) return regList!!
            combList.sortWith(compareBy<Event> { it.kind }.thenBy { it.unitId })
            if (regList == null) return combList
            val combined = ArrayList<Event>(regList.size + combList.size)
            combined.addAll(regList)
            combined.addAll(combList)
            return combined
        }

        val events = filterEvents(rawEvents)
        val results: List<ActionResult> = if (rawActionResults.isEmpty()) {
            emptyList()
        } else {
            var owned: ArrayList<ActionResult>? = null
            for (i in 0 until rawActionResults.size) {
                val r = rawActionResults[i]
                if (actionResultOwners[r] == playerId) {
                    val projected = if (r is ActionResult.Accepted) {
                        ActionResult.Accepted(r.actionId, filterEvents(r.events), r.queuedForStep)
                    } else {
                        r
                    }
                    val list = owned ?: ArrayList<ActionResult>(4).also { owned = it }
                    list.add(projected)
                }
            }
            owned ?: emptyList()
        }
        val terrainMask = resolveAuthorizedTerrainMask(knowledge, buildingRevision, authorizedBuildings, playableZoneMask)
        val sanitizedMatchOutcome = PlayerObservationProjectorExtras.sanitizeMatchOutcomeForViewer(
            outcome = matchOutcome,
            viewerPlayerId = playerId,
            hasFogVision = scenarioHasFog || vision != null || knowledge != null,
            spectatorIncludeAllQueues = spectatorIncludeAllQueues,
        )
        val aiRev = ++aiDirectRevision
        return PlayerObservation(
            sampleId = "${worldId}:$playerId:${if (hasAdvanced) "step$stepIndex" else "initial"}:${vision?.epoch ?: 0L}:ai$aiRev",
            worldId = worldId,
            scenarioId = scenarioId,
            playerId = playerId,
            stepIndex = stepIndex,
            simulationTime = simulationTime,
            vision = vision,
            knowledge = knowledge,
            units = visibleUnits,
            events = events,
            actionResults = results,
            projectiles = emptyList(),
            projectileEvents = emptyList(),
            balance = balance,
            factoryQueues = factoryQueues,
            upgradeQueues = upgradeQueues,
            credits = credits,
            weapons = emptyList(),
            matchOutcome = sanitizedMatchOutcome,
            authorizedTerrain = terrainMask,
            constructionBlueprints = ownBlueprints,
            destroyedBuildings = ownDestroyed,
            fogBuildingGhosts = filterHiddenFogGhosts(vision, rememberedBuildings, visibleIds, playableZoneMask),
            cohortMissions = cohortMissions,
            ownUnitCohortMissionIds = ownUnitCohortMissionIds,
            cohortMissionEvents = cohortMissionEvents,
            subWorldId = subWorldId,
            playableZone = PlayableZoneRuntime.toObservation(playableZoneMask),
        )
    }

    internal val isCommandCapableForAi: Boolean get() = commandControl
    internal fun isFactoryType(typeId: String): Boolean = typeId in factoryTypes
    internal fun isUpgradeType(typeId: String): Boolean = typeId in upgradeTypes
    private var aiDirectRevision: Long = 0L

    fun observe(frame: PlayerObservationFrame): PlayerObservation {
        val observation = frame.current
        val vision = frame.vision
        val knowledge = frame.knowledge
        val pzRev = frame.playableZoneMask?.revision ?: -1L
        val cached = cachedObservation
        if (cached?.source === observation &&
            cached.committed === frame.committed &&
            cached.key.epoch == vision?.epoch &&
            cached.key.knowledgeRevision == knowledge?.revision &&
            cached.key.buildingRevision == frame.buildingRevision &&
            cached.key.actionRevision == frame.actionRevision &&
            cached.key.blueprintRevision == frame.blueprintRevision &&
            cached.key.destroyedBuildingRevision == frame.destroyedBuildingRevision &&
            cached.key.fogBuildingGhostRevision == frame.fogBuildingGhostRevision &&
            cached.key.cohortMissionRevision == frame.cohortMissionRevision &&
            cached.key.playableZoneRevision == pzRev && cached.key.extras == frame.extras &&
            cached.observation.customResources == frame.customResources &&
            cached.rawMatchOutcome == observation.matchOutcome
        ) {
            cacheHits++
            return cached.observation
        }
        fullProjections++
        val visible = projectVisibleUnits(observation, vision, frame)
        val visibleById = HashMap<String, UnitObservation>((visible.size * 4) / 3 + 2).also { map ->
            for (i in 0 until visible.size) {
                val u = visible[i]
                map[u.unitId] = u
            }
        }
        val ids = visibleById.keys
        val weapons = projectVisibleWeapons(observation, visibleById, ids)
        // Keep the committed step's events when immediate actions replace the host observation.
        // Hidden actions must neither erase these events nor advance the player's sample identity.
        val committed = frame.committed?.takeIf { it !== observation }
        val combinedEvents = when {
            committed == null || committed.events.isEmpty() -> observation.events
            observation.events.isEmpty() -> committed.events
            else -> committed.events + observation.events
        }
        val events = projectVisibleEvents(combinedEvents, frame, ids, visibleById)
        val combinedCohortEvents = when {
            committed == null || committed.cohortMissionEvents.isEmpty() -> observation.cohortMissionEvents
            observation.cohortMissionEvents.isEmpty() -> committed.cohortMissionEvents
            else -> committed.cohortMissionEvents + observation.cohortMissionEvents
        }
        val ownCohortMissionEvents = if (combinedCohortEvents.isEmpty()) {
            emptyList()
        } else {
            combinedCohortEvents.filter { it.ownerPlayerId == playerId }
        }
        val combinedResults = when {
            committed == null || committed.actionResults.isEmpty() -> observation.actionResults
            observation.actionResults.isEmpty() -> committed.actionResults
            else -> committed.actionResults + observation.actionResults
        }
        val results = if (combinedResults.isEmpty()) {
            emptyList()
        } else {
            combinedResults.filter { frame.resultOwner(it) == playerId }.map {
                if (it is ActionResult.Accepted) ActionResult.Accepted(it.actionId, projectVisibleEvents(it.events, frame, ids, visibleById), it.queuedForStep) else it
            }
        }
        val rawProjectileEvents = when {
            committed == null || committed.projectileEvents.isEmpty() -> observation.projectileEvents
            observation.projectileEvents.isEmpty() -> committed.projectileEvents
            else -> committed.projectileEvents + observation.projectileEvents
        }
        val projection = projectVisibleProjectiles(observation, vision, ids, rawProjectileEvents)
        val balance = observation.economy?.balances?.get(playerId)
        val credits = observation.economy?.preciseBalances?.get(playerId)
        val includeAllSpectatorQueues = spectatorIncludeAllQueues && vision == null && knowledge == null
        val factoryQueues = projectFactoryQueues(observation, visible, includeAllSpectatorQueues)
        val playerUpgrades = projectUpgradeQueues(observation, visible, includeAllSpectatorQueues)
        val matchOutcome = PlayerObservationProjectorExtras.sanitizeMatchOutcomeForViewer(
            outcome = observation.matchOutcome,
            viewerPlayerId = playerId,
            hasFogVision = scenarioHasFog || vision != null || knowledge != null,
            spectatorIncludeAllQueues = spectatorIncludeAllQueues,
        )
        val terrainMask = resolveAuthorizedTerrainMask(knowledge, frame.buildingRevision, frame.authorizedBuildings, frame.playableZoneMask)
        val ownBlueprints = frame.ownBlueprints
        val ownDestroyed = frame.ownDestroyedBuildings
        val hiddenFogGhosts = filterHiddenFogGhosts(vision, frame.rememberedBuildings, ids, frame.playableZoneMask)
        val worldTexts = PlayerObservationProjectorExtras.projectWorldTexts(
            subWorldId, map, knowledge, frame.playableZoneMask, frame.extras,
        )
        val cachedKey = cached?.key
        val key = PlayerObservationKey(
            observation.stepIndex, observation.simulationTime, vision?.epoch, knowledge?.revision,
            frame.buildingRevision, frame.actionRevision, frame.blueprintRevision, frame.destroyedBuildingRevision,
            frame.fogBuildingGhostRevision, frame.cohortMissionRevision, pzRev, frame.extras, worldTexts,
            visible, events, results, projection.projectiles, projection.events,
            balance, factoryQueues, playerUpgrades, credits, weapons, matchOutcome,
            ownBlueprints, ownDestroyed, hiddenFogGhosts,
            frame.ownCohortMissions, frame.ownUnitCohortMissionIds, ownCohortMissionEvents,
        )
        // Cheap scalar revision short-circuit before deep list structural equality (`ENG-P024-003` Top 5)
        if (cached != null && cachedKey != null &&
            cachedKey.step == key.step &&
            cachedKey.time == key.time &&
            cachedKey.epoch == key.epoch &&
            cachedKey.knowledgeRevision == key.knowledgeRevision &&
            cachedKey.buildingRevision == key.buildingRevision &&
            cachedKey.actionRevision == key.actionRevision &&
            cachedKey.blueprintRevision == key.blueprintRevision &&
            cachedKey.destroyedBuildingRevision == key.destroyedBuildingRevision &&
            cachedKey.fogBuildingGhostRevision == key.fogBuildingGhostRevision &&
            cachedKey.cohortMissionRevision == key.cohortMissionRevision &&
            cachedKey.playableZoneRevision == key.playableZoneRevision &&
            cachedKey.balance == key.balance &&
            cachedKey.credits == key.credits &&
            cachedKey.matchOutcome == key.matchOutcome &&
            cached.observation.customResources == frame.customResources && cachedKey == key
        ) {
            cachedObservation = cached.copy(source = observation, committed = frame.committed, rawMatchOutcome = observation.matchOutcome)
            return cached.observation
        }
        val playerRevision = (cached?.revision ?: -1L) + 1L
        val result = PlayerObservation(
            "${worldId}:$playerId:${if (frame.hasAdvanced) "step${observation.stepIndex}" else "initial"}:${vision?.epoch ?: 0L}:$playerRevision",
            worldId, scenarioId, playerId, observation.stepIndex, observation.simulationTime, vision, knowledge,
            visible, events, results, projection.projectiles, projection.events, balance, factoryQueues, playerUpgrades, credits, weapons,
            matchOutcome = matchOutcome, authorizedTerrain = terrainMask,
            constructionBlueprints = ownBlueprints, destroyedBuildings = ownDestroyed,
            fogBuildingGhosts = hiddenFogGhosts,
            cohortMissions = frame.ownCohortMissions,
            ownUnitCohortMissionIds = frame.ownUnitCohortMissionIds,
            cohortMissionEvents = ownCohortMissionEvents,
            subWorldId = subWorldId,
            playableZone = PlayableZoneRuntime.toObservation(frame.playableZoneMask),
            tileDeltaRevision = frame.extras.tileDeltaRevision,
            tileDeltas = frame.extras.tileDeltas,
            authoritativeMessages = frame.extras.authoritativeMessages,
            objectives = frame.extras.objectives,
            alliedPlayerIds = frame.extras.alliedPlayerIds,
            forbiddenBuildTypes = frame.extras.forbiddenBuildTypes,
            worldTexts = worldTexts,
            screenTexts = frame.extras.screenTexts, stages = frame.extras.stages, buttons = frame.extras.buttons,
            displays = frame.extras.displays,
            customResources = frame.customResources,
        )
        cachedObservation = CachedPlayerObservation(key, result, playerRevision, observation, frame.committed, observation.matchOutcome)
        return result
    }

    internal fun recordExtrasSignature(sig: Long) {
        cachedExtrasSignature = sig
    }

    private fun projectVisibleUnits(
        observation: Observation,
        vision: VisionSnapshot?,
        frame: PlayerObservationFrame,
    ): List<UnitObservation> {
        val visibleUnits = if (vision != null && vision.isEmpty()) {
            emptyList()
        } else {
            val allUnits = observation.units
            val out = ArrayList<UnitObservation>(allUnits.size)
            val hasNativePlacements = frame.nativeTransportPlacements.isNotEmpty()
            val activePz = frame.playableZoneMask?.takeIf { !it.isFullOpen }
            val allById = if (activePz != null) {
                HashMap<String, UnitObservation>(allUnits.size * 2).also { m ->
                    for (i in 0 until allUnits.size) m[allUnits[i].unitId] = allUnits[i]
                }
            } else null
            for (i in 0 until allUnits.size) {
                val u = allUnits[i]
                if (u.carriedBy != null) continue
                if (filterBySubWorld && u.worldId != subWorldId) continue
                val pos = if (hasNativePlacements && u.unitId in frame.nativeTransportPlacements) {
                    Transport.queryPosition(u.position, true, map)
                } else {
                    u.position
                }
                if (activePz != null) {
                    val parentPos = u.attachment?.parentUnitId?.let { allById?.get(it)?.position } ?: pos
                    if (!activePz.isPlayableWorldPoint(parentPos.x, parentPos.y, tileWidth, tileHeight)) continue
                }
                if (isVisible(vision, pos)) out.add(u)
            }
            out
        }
        val visibleIds = HashSet<String>((visibleUnits.size * 4) / 3 + 2).also { set ->
            for (i in 0 until visibleUnits.size) set.add(visibleUnits[i].unitId)
        }
        val visible = ArrayList<UnitObservation>(visibleUnits.size)
        for (i in 0 until visibleUnits.size) {
            val it = visibleUnits[i]
            if (it.ownerPlayerId != playerId) {
                visible.add(
                    it.copy(
                        moveTarget = null, moveArrival = null, cohortEscortYielding = false, holdPosition = false, factoryExitPhasing = false, pathPoints = emptyList(),
                        attackTargetId = null, cooldown = null, pointDefense = null, tasks = emptyList(),
                        constructionTargetId = null, transportExit = null, transport = null, unitActions = null,
                        attachmentOverview = null, factoryRally = null, buildGates = emptyMap(), sitePaidCredits = null,
                        attachment = it.attachment?.takeIf { relation -> relation.parentUnitId in visibleIds },
                        submarine = it.submarine?.copy(surfaceIntent = null, verticalSpeed = null),
                        amphibiousJet = it.amphibiousJet?.copy(flyingIntent = null, verticalSpeed = null, canDive = null),
                    ),
                )
            } else {
                val rawTasks = it.tasks
                var tasksChanged = false
                val ownerTasks: List<UnitTask> = if (rawTasks.isEmpty()) {
                    emptyList()
                } else {
                    for (ti in 0 until rawTasks.size) {
                        val tid = rawTasks[ti].targetUnitId
                        if (tid != null && tid !in visibleIds) {
                            tasksChanged = true
                            break
                        }
                    }
                    if (!tasksChanged) {
                        rawTasks
                    } else {
                        val sanitized = ArrayList<UnitTask>(rawTasks.size)
                        for (ti in 0 until rawTasks.size) {
                            val task = rawTasks[ti]
                            sanitized.add(
                                if (task.targetUnitId != null && task.targetUnitId !in visibleIds) task.copy(targetUnitId = null) else task,
                            )
                        }
                        Collections.unmodifiableList(sanitized)
                    }
                }
                val hideAttack = it.attackTargetId != null && it.attackTargetId !in visibleIds
                val hideConstruct = it.constructionTargetId != null && it.constructionTargetId !in visibleIds
                val projected = if (hideAttack) {
                    it.copy(
                        moveTarget = null, pathPoints = emptyList(), attackTargetId = null, tasks = ownerTasks,
                        constructionTargetId = if (hideConstruct) null else it.constructionTargetId,
                    )
                } else if (tasksChanged || hideConstruct) {
                    it.copy(
                        tasks = ownerTasks,
                        constructionTargetId = if (hideConstruct) null else it.constructionTargetId,
                    )
                } else {
                    it
                }
                visible.add(projected)
            }
        }
        return visible
    }

    private fun projectVisibleWeapons(
        observation: Observation,
        visibleById: Map<String, UnitObservation>,
        ids: Set<String>,
    ): List<VisibleUnitWeapon> = observation.combat?.weapons.orEmpty().filter {
        it.weaponName != null && visibleById[it.unitId]?.alive == true
    }.map { state ->
        val own = visibleById.getValue(state.unitId).ownerPlayerId == playerId
        VisibleUnitWeapon(
            state.unitId, checkNotNull(state.weaponName), checkNotNull(state.turretHeading),
            checkNotNull(state.pivot), checkNotNull(state.muzzle), state.cooldown.takeIf { own },
            state.warmup.takeIf { own }, state.targetUnitId?.takeIf { own && it in ids },
        )
    }.sortedBy { it.unitId }

    private fun projectVisibleEvents(
        events: List<Event>,
        frame: PlayerObservationFrame,
        ids: Set<String>,
        visibleById: Map<String, UnitObservation>,
    ): List<Event> {
        if (events.isEmpty()) return emptyList()
        val allowed = events.filter { event ->
            if (event.kind in GLOBAL_MATCH_EVENT_KINDS) {
                true
            } else if (event.kind == "building-reclaimed") {
                frame.reclaimedOwner(event.unitId) == playerId
            } else if (event.kind in BLUEPRINT_OWNER_ONLY_EVENT_KINDS) {
                ConstructionBlueprintPool.ownerOfBlueprintId(event.unitId) == playerId
            } else if (event.kind == DESTROYED_RECORD_ERASED_EVENT_KIND) {
                DestroyedBuildingLog.ownerOfRecordId(event.unitId) == playerId
            } else {
                event.unitId != null && event.unitId in ids &&
                    (!(event.kind.startsWith("production-") || event.kind.startsWith("upgrade-") || event.kind.startsWith("unit-action-") ||
                        event.kind == "rally-set" || event.kind == "rally-cleared" ||
                        event.kind in OWNER_ONLY_EVENT_KINDS) ||
                        visibleById[event.unitId]?.ownerPlayerId == playerId)
            }
        }
        if (allowed.isEmpty()) return emptyList()
        return allowed.filter { it.kind !in COMBAT_CANONICAL_EVENT_KINDS } + allowed.filter { it.kind in COMBAT_CANONICAL_EVENT_KINDS }
            .sortedWith(compareBy<Event> { it.kind }.thenBy { it.unitId })
    }

    private fun projectVisibleProjectiles(
        observation: Observation,
        vision: VisionSnapshot?,
        ids: Set<String>,
        rawProjectileEvents: List<ProjectileEventObservation>,
    ): ProjectileProjectionResult {
        val projectedEvents = rawProjectileEvents.mapNotNull { event ->
            val value = event.projectile
            if (filterBySubWorld && value.worldId != subWorldId) return@mapNotNull null
            if ((!value.alwaysVisibleInFog && !isVisible(vision, value.position)) ||
                value.lightning?.let { !isVisible(vision, it.end) } == true ||
                value.beam?.let { !isVisible(vision, it.end) } == true
            ) return@mapNotNull null
            val interceptor = event.interceptorUnitId.takeIf { it in ids }
            val publicInterception = event.kind == "intercepted" &&
                value.appearance == ProjectileAppearance.NUCLEAR && value.alwaysVisibleInFog
            if (event.interceptorUnitId != null && interceptor == null && !publicInterception) return@mapNotNull null
            val target = value.targetUnitId.takeIf { it in ids }
            val source = value.sourceUnitId.takeIf { it in ids }
            val beam = if (source == null) value.beam?.copy(resourceUnitType = null) else value.beam
            ProjectedProjectileEvent(
                value.objectId, event.kind, value.position, value.heading, value.height,
                source, target, event.damage.takeIf { target != null }, interceptor,
                value.areaExpansion?.radius, value.sourceWeaponName?.takeIf { source != null }, value.appearance, value.lightning, beam,
            )
        }
        return projectileProjection.project(
            observation.projectiles.filter {
                (!filterBySubWorld || it.worldId == subWorldId) &&
                (it.alwaysVisibleInFog || isVisible(vision, it.position)) &&
                    (it.lightning?.let { line -> isVisible(vision, line.end) } ?: true) &&
                    (it.beam?.let { line -> isVisible(vision, line.end) } ?: true)
            }.map { shot ->
                val beam = shot.beam
                if (beam?.resourceUnitType == null) shot
                else if (shot.sourceUnitId in ids) shot.copy(beam = beam.copy(visibleSourceUnitId = shot.sourceUnitId))
                else shot.copy(beam = beam.copy(resourceUnitType = null))
            },
            projectedEvents,
            observation.projectiles.mapTo(mutableSetOf()) { it.objectId }.also { retained ->
                rawProjectileEvents.forEach { retained += it.projectile.objectId }
            },
        )
    }

    private fun projectFactoryQueues(
        observation: Observation,
        visible: List<UnitObservation>,
        includeAllSpectatorQueues: Boolean,
    ): List<FactoryQueueObservation> = if (commandControl || includeAllSpectatorQueues) {
        visible.filter {
            (includeAllSpectatorQueues || it.ownerPlayerId == playerId) && it.alive && it.typeId in factoryTypes
        }.sortedBy { it.unitId }.map { factory ->
            FactoryQueueObservation(
                factory.unitId,
                observation.economy?.queuedProduction?.get(factory.unitId).orEmpty()
                    .map { ProductionQueueItem(it.typeId, it.progress) },
                factory.factoryRally,
            )
        }
    } else emptyList()

    private fun projectUpgradeQueues(
        observation: Observation,
        visible: List<UnitObservation>,
        includeAllSpectatorQueues: Boolean,
    ): List<UpgradeQueueObservation> = if (commandControl || includeAllSpectatorQueues) {
        visible.filter { (includeAllSpectatorQueues || it.ownerPlayerId == playerId) && it.alive && it.typeId in upgradeTypes }
            .sortedBy { it.unitId }.map { unit ->
                UpgradeQueueObservation(
                    unit.unitId,
                    observation.upgrades?.queues?.get(unit.unitId).orEmpty().map {
                        UpgradeQueueItem(it.actionKey, it.targetTypeId, it.progress)
                    },
                )
            }
    } else emptyList()

    companion object {
        private val staticMaskCache = WeakHashMap<MapDefinition, IntArray>()

        private fun sharedStaticKnownOpenMask(map: MapDefinition): IntArray {
            synchronized(staticMaskCache) {
                staticMaskCache[map]?.let { return it }
            }
            val w = map.widthTiles
            val h = map.heightTiles
            val out = IntArray(w * h)
            val landBlocking = map.blocking
            val waterBlocking = map.waterBlocking
            val hoverBlocking = map.hoverBlocking
            val overCliffBlocking = map.overCliffBlocking
            val overCliffWaterBlocking = map.overCliffWaterBlocking
            for (row in 0 until h) {
                val rowBase = row * w
                for (col in 0 until w) {
                    var bits = PlayerAuthorizedTerrainMask.BIT_KNOWN
                    if (map.isResourcePool(col, row)) {
                        bits = bits or PlayerAuthorizedTerrainMask.BIT_RESOURCE_POOL
                    }
                    if (map.isBuildingBlocked(col, row)) {
                        bits = bits or PlayerAuthorizedTerrainMask.BIT_BLOCK_BUILDINGS
                    }
                    val staticLandPass = !landBlocking.isBlocked(col, row)
                    val staticWaterPass = !waterBlocking.isBlocked(col, row)
                    val staticHoverPass = !hoverBlocking.isBlocked(col, row)
                    val staticOverCliffPass = !overCliffBlocking.isBlocked(col, row)
                    val staticOverCliffWaterPass = !overCliffWaterBlocking.isBlocked(col, row)
                    val kindCode = when {
                        map.isLiquid(col, row) -> PlayerAuthorizedTerrainMask.KIND_WATER
                        map.isCliff(col, row) -> PlayerAuthorizedTerrainMask.KIND_CLIFF
                        !staticLandPass -> PlayerAuthorizedTerrainMask.KIND_IMPASSABLE
                        else -> PlayerAuthorizedTerrainMask.KIND_LAND
                    }
                    bits = bits or (kindCode shl PlayerAuthorizedTerrainMask.KIND_SHIFT)
                    if (staticLandPass) {
                        bits = bits or PlayerAuthorizedTerrainMask.BIT_STATIC_PASS_LAND or PlayerAuthorizedTerrainMask.BIT_PASS_LAND
                    }
                    if (staticWaterPass) {
                        bits = bits or PlayerAuthorizedTerrainMask.BIT_STATIC_PASS_WATER or PlayerAuthorizedTerrainMask.BIT_PASS_WATER
                    }
                    if (staticHoverPass) {
                        bits = bits or PlayerAuthorizedTerrainMask.BIT_STATIC_PASS_HOVER or PlayerAuthorizedTerrainMask.BIT_PASS_HOVER
                    }
                    if (staticOverCliffPass) {
                        bits = bits or PlayerAuthorizedTerrainMask.BIT_STATIC_PASS_OVER_CLIFF or PlayerAuthorizedTerrainMask.BIT_PASS_OVER_CLIFF
                    }
                    if (staticOverCliffWaterPass) {
                        bits = bits or PlayerAuthorizedTerrainMask.BIT_STATIC_PASS_OVER_CLIFF_WATER or PlayerAuthorizedTerrainMask.BIT_PASS_OVER_CLIFF_WATER
                    }
                    out[rowBase + col] = bits
                }
            }
            synchronized(staticMaskCache) {
                staticMaskCache[map]?.let { return it }
                staticMaskCache[map] = out
                return out
            }
        }

        private val GLOBAL_MATCH_EVENT_KINDS = setOf("player-surrendered", "player-eliminated", "match-ended")
        private val BLUEPRINT_OWNER_ONLY_EVENT_KINDS = setOf(
            "blueprint-placed", "blueprint-cancelled", "blueprint-invalidated-fog", "blueprint-expedited",
        )
        private const val DESTROYED_RECORD_ERASED_EVENT_KIND = "destroyed-record-erased"
        private val OWNER_ONLY_EVENT_KINDS = setOf(
            "construction-unavailable", "construction-insufficient-funds", "construction-queue-full",
            "maintenance-completed", "movement-nearest-reached", "submarine-surface-requested",
            "submarine-dive-requested", "amphibious-fly-requested", "amphibious-dive-requested",
            "unit-loaded", "unload-started", "unload-cancelled", "loading-cancelled",
            "unload-blocked", "hold-position-enabled",
        )
        private val COMBAT_CANONICAL_EVENT_KINDS = setOf(
            "projectile-fired", "unit-damaged", "shield-damaged", "unit-died",
            "production-queued", "production-cancelled", "production-refunded", "unit-produced",
            "upgrade-queued", "upgrade-cancelled", "upgrade-completed", "upgrade-refunded",
        )
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.AutomaticVision
import com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge
import com.rustedwarfare.reforge.core.knowledge.QuantizedVisionSource
import com.rustedwarfare.reforge.core.knowledge.VisionGeometry
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.knowledge.VisibleTerrainCell
import com.rustedwarfare.reforge.core.navigation.PathSearchReason
import com.rustedwarfare.reforge.core.navigation.TacticalRouteResolution
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.navigation.movementBlocked
import java.util.Collections

internal class MutablePlayerMatchStats(
    val playerId: String,
    val teamId: String?,
    val normalizedTeamKey: String,
    var status: MatchPlayerStatus = MatchPlayerStatus.ACTIVE,
    var eliminationReason: MatchEliminationReason? = null,
    var eliminatedAtStep: Long? = null,
    var unitsProduced: Int = 0,
    var buildingsConstructed: Int = 0,
    var unitsKilled: Int = 0,
    var unitsLost: Int = 0,
    var totalIncomeCredits: Double = 0.0,
) {
    fun copy(): MutablePlayerMatchStats = MutablePlayerMatchStats(
        playerId = playerId,
        teamId = teamId,
        normalizedTeamKey = normalizedTeamKey,
        status = status,
        eliminationReason = eliminationReason,
        eliminatedAtStep = eliminatedAtStep,
        unitsProduced = unitsProduced,
        buildingsConstructed = buildingsConstructed,
        unitsKilled = unitsKilled,
        unitsLost = unitsLost,
        totalIncomeCredits = totalIncomeCredits,
    )

    fun toObservation(): PlayerMatchStats = PlayerMatchStats(
        playerId = playerId,
        teamId = teamId,
        status = status,
        eliminationReason = eliminationReason,
        eliminatedAtStep = eliminatedAtStep,
        unitsProduced = unitsProduced,
        buildingsConstructed = buildingsConstructed,
        unitsKilled = unitsKilled,
        unitsLost = unitsLost,
        totalIncomeCredits = totalIncomeCredits,
    )
}

internal class MatchRuntimeState(
    val publishMatchOutcome: Boolean,
    val winMode: MatchWinMode,
    val incomeMultiplier: Float,
    val initialDistinctTeamCount: Int,
    val participants: LinkedHashMap<String, MutablePlayerMatchStats>,
    var outcomeKind: MatchOutcomeKind = MatchOutcomeKind.ONGOING,
    var winningTeamId: String? = null,
    var winningPlayerIds: Set<String> = emptySet(),
    var finishedAtStep: Long? = null,
    var finishedAtTime: Double? = null,
) {
    fun fork(): MatchRuntimeState {
        val copiedParticipants = LinkedHashMap<String, MutablePlayerMatchStats>((participants.size * 4) / 3 + 2)
        for ((k, v) in participants) copiedParticipants[k] = v.copy()
        return MatchRuntimeState(
            publishMatchOutcome = publishMatchOutcome,
            winMode = winMode,
            incomeMultiplier = incomeMultiplier,
            initialDistinctTeamCount = initialDistinctTeamCount,
            participants = copiedParticipants,
            outcomeKind = outcomeKind,
            winningTeamId = winningTeamId,
            winningPlayerIds = winningPlayerIds,
            finishedAtStep = finishedAtStep,
            finishedAtTime = finishedAtTime,
        )
    }

    fun observe(): MatchOutcomeObservation? {
        if (!publishMatchOutcome) return null
        return MatchOutcomeObservation(
            winMode = winMode,
            kind = outcomeKind,
            winningTeamId = winningTeamId,
            winningPlayerIds = winningPlayerIds,
            finishedAtStep = finishedAtStep,
            finishedAtTime = finishedAtTime,
            playerStats = participants.values.map { it.toObservation() },
        )
    }
}

/**
 * Match rules, economy income, production/upgrade/construction coordination, and player vision/building
 * knowledge projection extracted from [SimulationContext] (ENG-P018-001 / ADR-017).
 * Owned by the Phase VIII pt2 main track (`ENG-P018-003..004`).
 */
internal class MatchRuleEngine(private val stepRuntime: StepRuntimeAccess) {
    private var cachedBuildingTruthForMasks: BuildingTerrain? = null
    private class CachedUnitVision(
        val sourceKey: String,
        var owner: String,
        var xBits: Long,
        var yBits: Long,
        var radius: Int,
        var geometry: VisionGeometry,
        var quantized: QuantizedVisionSource?,
    )

    private var cachedBuildingKnowledgeMap: Map<String, BuildingKnowledge>? = null
    private var cachedBuildingVisibilityMasks: LongArray? = null
    private var cachedBuildingMaskWordsPerPlayer: Int = 0
    private var cachedStaticGroundMap: MapDefinition? = null
    private var cachedStaticGroundGids: IntArray? = null
    private var cachedRouteTypesDefsRef: Map<String, UnitDefinition>? = null
    private var cachedNonLandNonAirRouteTypes: List<MovementType>? = null
    private var buildingTerrainSyncedStep: Long = Long.MIN_VALUE
    private var buildingTerrainSyncedState: StepState? = null
    private var buildingTerrainSyncedEvents: Int = -1
    private var buildingTerrainSyncedUnitCount: Int = -1
    private var buildingTerrainSyncedRef: BuildingTerrain? = null
    private val unitVisionCache = HashMap<String, CachedUnitVision>()
    private var buildingMaskScratch: LongArray = LongArray(0)
    private var buildingChangedSeatsScratch: BooleanArray = BooleanArray(0)
    private val survivingPlayersScratch = HashSet<String>(16)
    private val newlyEliminatedScratch = ArrayList<Pair<MutablePlayerMatchStats, MatchEliminationReason>>(4)
    private val activeTeamsScratch = LinkedHashSet<String>(8)
    private val fogGhostAdvanceScratch = FogGhostAdvanceScratch()
    internal var buildingSeatRebuildsCountForTest: Long = 0L
        private set

    fun resetCaches() {
        cachedBuildingTruthForMasks = null
        cachedBuildingKnowledgeMap = null
        cachedBuildingVisibilityMasks = null
        cachedBuildingMaskWordsPerPlayer = 0
        cachedStaticGroundMap = null
        cachedStaticGroundGids = null
        cachedRouteTypesDefsRef = null
        cachedNonLandNonAirRouteTypes = null
        buildingTerrainSyncedStep = Long.MIN_VALUE
        buildingTerrainSyncedState = null
        buildingTerrainSyncedEvents = -1
        buildingTerrainSyncedUnitCount = -1
        buildingTerrainSyncedRef = null
        unitVisionCache.clear()
        fogGhostAdvanceScratch.reset()
        buildingSeatRebuildsCountForTest = 0L
    }

    fun updateBuildingCachesAfterCommit(committed: BuildingCommit?) {
        committed ?: return
        if (committed.visibilityMasks != null) {
            cachedBuildingTruthForMasks = committed.truth
            cachedBuildingKnowledgeMap = committed.owners
            cachedBuildingVisibilityMasks = committed.visibilityMasks
            cachedBuildingMaskWordsPerPlayer = committed.maskWordsPerPlayer
        } else if (committed.truth !== cachedBuildingTruthForMasks || committed.owners !== cachedBuildingKnowledgeMap) {
            cachedBuildingTruthForMasks = null
            cachedBuildingKnowledgeMap = null
            cachedBuildingVisibilityMasks = null
            cachedBuildingMaskWordsPerPlayer = 0
        }
    }

    fun prepareBuildings(views: Map<String, VisionSnapshot>?): BuildingCommit? {
        val old = stepRuntime.currentStepState.buildingTerrain ?: return null
        val input = checkNotNull(stepRuntime.currentScenario)
        val truth = BuildingTerrain.fromLive(input.map, stepRuntime.currentStepState.units.values, old)
        val liveEntries = truth.liveEntries
        if (truth === old && liveEntries.isEmpty() && stepRuntime.currentStepState.buildingKnowledge.size == input.players.size) {
            var allEmpty = true
            for (player in input.players) {
                val prev = stepRuntime.currentStepState.buildingKnowledge[player.playerId]
                if (prev == null || prev.cells.isNotEmpty()) {
                    allEmpty = false
                    break
                }
            }
            if (allEmpty) {
                return BuildingCommit(truth, stepRuntime.currentStepState.buildingKnowledge, emptyMap())
            }
        }
        val playerCount = input.players.size
        val wordsPerPlayer = (liveEntries.size + 63) ushr 6
        var selectiveReuse = false
        if (truth === old && stepRuntime.currentStepState.buildingKnowledge.size == playerCount) {
            if (views == null && cachedBuildingTruthForMasks === truth && cachedBuildingKnowledgeMap === stepRuntime.currentStepState.buildingKnowledge) {
                return BuildingCommit(truth, stepRuntime.currentStepState.buildingKnowledge, emptyMap())
            }
            val prevMasks = cachedBuildingVisibilityMasks
            if (wordsPerPlayer > 0 && cachedBuildingTruthForMasks === truth &&
                cachedBuildingKnowledgeMap === stepRuntime.currentStepState.buildingKnowledge &&
                cachedBuildingMaskWordsPerPlayer == wordsPerPlayer &&
                prevMasks != null && prevMasks.size == playerCount * wordsPerPlayer
            ) {
                val totalWords = playerCount * wordsPerPlayer
                if (buildingMaskScratch.size < totalWords) buildingMaskScratch = LongArray(totalWords)
                if (buildingChangedSeatsScratch.size < playerCount) buildingChangedSeatsScratch = BooleanArray(playerCount)
                var anyChanged = false
                for (pi in 0 until playerCount) {
                    val view = views?.getValue(input.players[pi].playerId)
                    val baseWord = pi * wordsPerPlayer
                    var seatChanged = false
                    for (wordIdx in 0 until wordsPerPlayer) {
                        val entryStart = wordIdx shl 6
                        val entryEnd = minOf(liveEntries.size, entryStart + 64)
                        var curWord = 0L
                        for (i in entryStart until entryEnd) {
                            val entry = liveEntries[i]
                            if (view == null || view.contains(entry.anchorCol, entry.anchorRow)) {
                                curWord = curWord or (1L shl (i - entryStart))
                            }
                        }
                        buildingMaskScratch[baseWord + wordIdx] = curWord
                        if (curWord != prevMasks[baseWord + wordIdx]) {
                            seatChanged = true
                        }
                    }
                    buildingChangedSeatsScratch[pi] = seatChanged
                    if (seatChanged) anyChanged = true
                }
                if (!anyChanged) {
                    return BuildingCommit(truth, stepRuntime.currentStepState.buildingKnowledge, emptyMap())
                }
                selectiveReuse = true
            }
        }
        val owners = linkedMapOf<String, BuildingKnowledge>()
        val discoveries = linkedMapOf<String, Map<Pair<Int, Int>, Long>>()
        var changedPlayers: MutableSet<String>? = null
        val nextMasks = if (wordsPerPlayer > 0) {
            if (selectiveReuse) buildingMaskScratch.copyOf(playerCount * wordsPerPlayer)
            else LongArray(playerCount * wordsPerPlayer)
        } else null
        for (pi in 0 until playerCount) {
            val player = input.players[pi]
            val previous = stepRuntime.currentStepState.buildingKnowledge[player.playerId]
            if (selectiveReuse && !buildingChangedSeatsScratch[pi] && previous != null) {
                owners[player.playerId] = previous
                continue
            }
            buildingSeatRebuildsCountForTest++
            val view = views?.getValue(player.playerId)
            val authorized = LinkedHashSet<Pair<Int, Int>>(liveEntries.size * 9 + 4)
            val baseWord = pi * wordsPerPlayer
            if (selectiveReuse && nextMasks != null) {
                for (wordIdx in 0 until wordsPerPlayer) {
                    var bits = nextMasks[baseWord + wordIdx]
                    val entryStart = wordIdx shl 6
                    while (bits != 0L) {
                        val tz = java.lang.Long.numberOfTrailingZeros(bits)
                        authorized.addAll(liveEntries[entryStart + tz].footprint)
                        bits = bits and (bits - 1L)
                    }
                }
            } else {
                for (i in liveEntries.indices) {
                    val entry = liveEntries[i]
                    if (view == null || view.contains(entry.anchorCol, entry.anchorRow)) {
                        authorized.addAll(entry.footprint)
                        if (nextMasks != null) {
                            val wordIdx = baseWord + (i ushr 6)
                            nextMasks[wordIdx] = nextMasks[wordIdx] or (1L shl (i and 63))
                        }
                    }
                }
            }
            val next = BuildingKnowledge.projected(previous, authorized)
            owners[player.playerId] = next
            if (next !== previous) {
                val changed = changedPlayers ?: LinkedHashSet<String>(4).also { changedPlayers = it }
                changed.add(player.playerId)
                val prevCells = previous?.cells ?: emptySet()
                val added = next.cells - prevCells
                if (added.isNotEmpty()) {
                    discoveries[player.playerId] = Collections.unmodifiableMap(added.associateWith { next.revision })
                }
            }
        }
        val frozenOwners = Collections.unmodifiableMap(owners)
        val frozenChanged = changedPlayers?.let { Collections.unmodifiableSet(it) } ?: emptySet()
        return BuildingCommit(truth, frozenOwners, Collections.unmodifiableMap(discoveries), nextMasks, wordsPerPlayer, frozenChanged)
    }

    fun commitBuildings(next: BuildingCommit) {
        stepRuntime.currentStepState.buildingTerrain = next.truth
        stepRuntime.currentStepState.buildingKnowledge = next.owners
        stepRuntime.currentStepState.pendingBuildingDiscoveries = next.discoveries
        updateBuildingCachesAfterCommit(next)
    }

    fun prepareAutomaticKnowledge(): AutomaticKnowledgeCommit? {
        val input = checkNotNull(stepRuntime.currentScenario)
        if (input.automaticVision == null) return null
        val rules = checkNotNull(stepRuntime.knowledgeRules)
        val oldStores = checkNotNull(stepRuntime.currentStepState.knowledgeStores)
        val prevSnapshots = stepRuntime.currentStepState.automaticVisionSnapshots
        val state = stepRuntime.currentStepState
        val prevVisionState = state.automaticVisionState
        val geometry = VisionGeometry(
            worldId = stepRuntime.world.id,
            width = input.map.widthTiles,
            height = input.map.heightTiles,
            tileWidth = input.map.tileWidth,
            tileHeight = input.map.tileHeight,
        )
        if (unitVisionCache.size > stepRuntime.currentStepState.units.size * 2 + 64) {
            unitVisionCache.keys.retainAll(stepRuntime.currentStepState.units.keys)
        }
        // Zero-allocation unchanged-vision fast path (`ENG-P026-005`): when no temporary vision is active
        // and every live unit's quantized vision source matches `prevVisionState.sourcesById` verbatim,
        // bypass ArrayList/HashMap allocations and `AutomaticVision.projectPreQuantized` completely.
        val prevById = prevVisionState?.sourcesById
        if (prevSnapshots != null && prevById != null && state.temporaryVision.isEmpty() &&
            prevVisionState.geometry == geometry &&
            prevVisionState.players == input.players &&
            prevVisionState.sharing == rules.shareAlliedVision
        ) {
            var matchedOldCount = 0
            var anyDiff = false
            for (unit in stepRuntime.currentStepState.units.values) {
                if (!unit.alive || unit.carriedBy != null) continue
                val radius = effectiveFogSightRange(unit)
                if (radius <= 0) continue
                val xBits = unit.position.x.toRawBits()
                val yBits = unit.position.y.toRawBits()
                val cached = unitVisionCache[unit.unitId]
                val entry: CachedUnitVision
                val qs = if (cached != null &&
                    cached.geometry == geometry &&
                    cached.xBits == xBits &&
                    cached.yBits == yBits &&
                    cached.radius == radius &&
                    cached.owner == unit.ownerPlayerId
                ) {
                    entry = cached
                    cached.quantized
                } else {
                    val computed = QuantizedVisionSource.fromCoordinates(
                        owner = unit.ownerPlayerId,
                        worldX = unit.position.x,
                        worldY = unit.position.y,
                        radiusTiles = radius,
                        geometry = geometry,
                    )
                    if (cached != null) {
                        cached.owner = unit.ownerPlayerId
                        cached.xBits = xBits
                        cached.yBits = yBits
                        cached.radius = radius
                        cached.geometry = geometry
                        cached.quantized = computed
                        entry = cached
                    } else {
                        entry = CachedUnitVision(
                            sourceKey = "u:${unit.unitId}",
                            owner = unit.ownerPlayerId,
                            xBits = xBits,
                            yBits = yBits,
                            radius = radius,
                            geometry = geometry,
                            quantized = computed,
                        )
                        unitVisionCache[unit.unitId] = entry
                    }
                    computed
                }
                if (qs != null) {
                    val oldQs = prevById[entry.sourceKey]
                    if (oldQs == null || (oldQs !== qs && oldQs != qs)) {
                        anyDiff = true
                        break
                    }
                    matchedOldCount++
                }
            }
            if (!anyDiff && matchedOldCount == prevById.size) {
                val nextStores = LinkedHashMap<String, PlayerTerrainKnowledge>(input.players.size * 2)
                try {
                    for (pi in 0 until input.players.size) {
                        val id = input.players[pi].playerId
                        nextStores[id] = oldStores.getValue(id).forkUnchanged(stepRuntime.world).store
                    }
                    val nextGhosts = FogBuildingGhostMemory.advance(
                        previous = state.fogBuildingGhosts,
                        rules = rules,
                        input = input,
                        units = state.units,
                        views = prevSnapshots,
                        scratch = fogGhostAdvanceScratch,
                    )
                    return AutomaticKnowledgeCommit(nextStores, prevSnapshots, emptyMap(), prevVisionState, fogBuildingGhosts = nextGhosts)
                } catch (failure: Exception) {
                    nextStores.values.forEach { it.close() }
                    throw failure
                }
            }
        }
        val expectedCount = stepRuntime.currentStepState.units.size + state.temporaryVision.size
        val quantized = ArrayList<QuantizedVisionSource>(expectedCount)
        val sourcesById = HashMap<String, QuantizedVisionSource>((expectedCount * 4) / 3 + 4)
        for (unit in stepRuntime.currentStepState.units.values) {
            if (!unit.alive || unit.carriedBy != null) continue
            val radius = effectiveFogSightRange(unit)
            if (radius <= 0) continue
            val xBits = unit.position.x.toRawBits()
            val yBits = unit.position.y.toRawBits()
            val cached = unitVisionCache[unit.unitId]
            val entry: CachedUnitVision
            val qs = if (cached != null &&
                cached.geometry == geometry &&
                cached.xBits == xBits &&
                cached.yBits == yBits &&
                cached.radius == radius &&
                cached.owner == unit.ownerPlayerId
            ) {
                entry = cached
                cached.quantized
            } else {
                val computed = QuantizedVisionSource.fromCoordinates(
                    owner = unit.ownerPlayerId,
                    worldX = unit.position.x,
                    worldY = unit.position.y,
                    radiusTiles = radius,
                    geometry = geometry,
                )
                if (cached != null) {
                    cached.owner = unit.ownerPlayerId
                    cached.xBits = xBits
                    cached.yBits = yBits
                    cached.radius = radius
                    cached.geometry = geometry
                    cached.quantized = computed
                    entry = cached
                } else {
                    entry = CachedUnitVision(
                        sourceKey = "u:${unit.unitId}",
                        owner = unit.ownerPlayerId,
                        xBits = xBits,
                        yBits = yBits,
                        radius = radius,
                        geometry = geometry,
                        quantized = computed,
                    )
                    unitVisionCache[unit.unitId] = entry
                }
                computed
            }
            if (qs != null) {
                quantized.add(qs)
                sourcesById[entry.sourceKey] = qs
            }
        }
        val tempVision = state.temporaryVision
        for (ti in 0 until tempVision.size) {
            val temp = tempVision[ti]
            val qs = QuantizedVisionSource.fromCoordinates(temp.owner, temp.position.x, temp.position.y, 15, geometry)
            if (qs != null) {
                quantized.add(qs)
                sourcesById["t:$ti"] = qs
            }
        }
        val vision = AutomaticVision.projectPreQuantized(
            previous = prevVisionState,
            geometry = geometry,
            epoch = 0L,
            players = input.players,
            quantized = quantized,
            sharing = rules.shareAlliedVision,
            sourcesById = sourcesById,
        )
        // Fast path: when quantized vision footprints are 100% identical to the committed step,
        // neither VisionSnapshot.epoch nor PlayerTerrainKnowledge changes for any seat.
        if (prevSnapshots != null && vision.state === prevVisionState) {
            val nextStores = linkedMapOf<String, PlayerTerrainKnowledge>()
            try {
                for (player in input.players) {
                    val id = player.playerId
                    nextStores[id] = oldStores.getValue(id).forkUnchanged(stepRuntime.world).store
                }
                val nextGhosts = FogBuildingGhostMemory.advance(
                    previous = state.fogBuildingGhosts,
                    rules = rules,
                    input = input,
                    units = state.units,
                    views = prevSnapshots,
                    scratch = fogGhostAdvanceScratch,
                )
                return AutomaticKnowledgeCommit(nextStores, prevSnapshots, emptyMap(), vision.state, fogBuildingGhosts = nextGhosts)
            } catch (failure: Exception) {
                nextStores.values.forEach { it.close() }
                throw failure
            }
        }

        val groundGids = if (cachedStaticGroundMap === input.map && cachedStaticGroundGids != null) {
            checkNotNull(cachedStaticGroundGids)
        } else {
            input.map.groundGids.also {
                cachedStaticGroundMap = input.map
                cachedStaticGroundGids = it
            }
        }
        val cachedGTypes = if (cachedRouteTypesDefsRef === input.unitDefinitions && cachedNonLandNonAirRouteTypes != null) {
            checkNotNull(cachedNonLandNonAirRouteTypes)
        } else {
            input.unitDefinitions.values.flatMap(UnitLocomotion::routeTypes)
                .filter { it != MovementType.LAND && it != MovementType.AIR }.distinct()
                .also {
                    cachedRouteTypesDefsRef = input.unitDefinitions
                    cachedNonLandNonAirRouteTypes = it
                }
        }
        val blocking = input.map.blocking
        val resolvedViews = linkedMapOf<String, VisionSnapshot>()
        val nextStores = linkedMapOf<String, PlayerTerrainKnowledge>()
        val discoveries = linkedMapOf<String, MutableMap<Pair<Int, Int>, Long>>()
        var changedKnowledgePlayers: MutableSet<String>? = null
        try {
            for (playerObj in input.players) {
                val player = playerObj.playerId
                val rawView = vision.views.getValue(player)
                val basicArea = checkNotNull(rawView.basicAreaRef)
                val effectiveArea = checkNotNull(rawView.effectiveAreaRef)
                val prevView = prevSnapshots?.get(player)
                val areaUnchanged = prevView != null &&
                    prevView.basicAreaRef === basicArea &&
                    prevView.effectiveAreaRef === effectiveArea
                val view = if (areaUnchanged) {
                    checkNotNull(prevView)
                } else {
                    val nextEpoch = if (prevView == null) 0L else Math.incrementExact(prevView.epoch)
                    if (rawView.epoch == nextEpoch) rawView
                    else VisionSnapshot.owned(stepRuntime.world.id, player, nextEpoch, basicArea, effectiveArea)
                }
                resolvedViews[player] = view
                val old = oldStores.getValue(player)
                val next = if (prevView != null && prevView.effectiveAreaRef === effectiveArea) {
                    old.forkUnchanged(stepRuntime.world)
                } else {
                    old.projectedFromVisionArea(
                        stepRuntime.world,
                        effectiveArea,
                        blocking,
                        groundGids,
                        input.map.staticLayerBlockMasks,
                    )
                }
                nextStores[player] = next.store
                if (next.changes.isNotEmpty()) {
                    val changed = changedKnowledgePlayers ?: LinkedHashSet<String>(4).also { changedKnowledgePlayers = it }
                    changed.add(player)
                    val after = next.store.snapshot(stepRuntime.world)
                    val gTypes = cachedGTypes
                    for (change in next.changes) {
                        if (change.after.visible && (
                                (change.before.lastKnownBlocked != true && change.after.lastKnownBlocked == true) ||
                                    gTypes.any { type ->
                                        val beforeBlocked = if (com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.hasMask(change.beforeLayerMask)) {
                                            com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.isBlocked(change.beforeLayerMask, type)
                                        } else {
                                            change.before.movementBlocked(type, input.map.tileSets)
                                        }
                                        val afterBlocked = if (com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.hasMask(change.afterLayerMask)) {
                                            com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.isBlocked(change.afterLayerMask, type)
                                        } else {
                                            change.after.movementBlocked(type, input.map.tileSets)
                                        }
                                        !beforeBlocked && afterBlocked
                                    }
                                )
                        ) {
                            discoveries.getOrPut(player) { linkedMapOf() }[
                                change.index % input.map.widthTiles to change.index / input.map.widthTiles,
                            ] = after.revision
                        }
                    }
                }
            }
            val frozenChanged = changedKnowledgePlayers?.let { Collections.unmodifiableSet(it) } ?: emptySet()
            val frozenViews = Collections.unmodifiableMap(resolvedViews)
            val nextGhosts = FogBuildingGhostMemory.advance(
                previous = state.fogBuildingGhosts,
                rules = rules,
                input = input,
                units = state.units,
                views = frozenViews,
                scratch = fogGhostAdvanceScratch,
            )
            return AutomaticKnowledgeCommit(nextStores, frozenViews, discoveries, vision.state, frozenChanged, nextGhosts)
        } catch (failure: Exception) {
            nextStores.values.forEach { it.close() }
            throw failure
        }
    }

    fun commitAutomaticKnowledge(next: AutomaticKnowledgeCommit) {
        stepRuntime.currentStepState.knowledgeStores?.values?.forEach { it.close() }
        stepRuntime.currentStepState.knowledgeStores = next.stores
        stepRuntime.currentStepState.automaticVisionSnapshots = next.views
        stepRuntime.currentStepState.automaticVisionState = next.visionState
        stepRuntime.currentStepState.fogBuildingGhosts = next.fogBuildingGhosts
        stepRuntime.currentStepState.pendingKnowledgeDiscoveries.clear()
        stepRuntime.currentStepState.pendingKnowledgeDiscoveries.putAll(next.discoveries)
    }

    fun visionFor(playerId: String): VisionSnapshot? = stepRuntime.currentStepState.automaticVisionSnapshots?.getValue(playerId)

    fun isVisibleTo(playerId: String, storedPosition: Position, nativeTransportPlacement: Boolean = false): Boolean {
        val view = visionFor(playerId) ?: return true
        val map = checkNotNull(stepRuntime.currentScenario).map
        val position = Transport.queryPosition(storedPosition, nativeTransportPlacement, map)
        if (!MapBounds.contains(
                map.widthTiles.toDouble() * map.tileWidth,
                map.heightTiles.toDouble() * map.tileHeight,
                position,
                0.0,
            )
        ) return false
        val column = MapBounds.cell(position.x, map.tileWidth, map.widthTiles)
        val row = MapBounds.cell(position.y, map.tileHeight, map.heightTiles)
        return view.contains(column, row)
    }

    private val buildingWorkAccess = object : BuildingWorkAccess {
        override fun path(worker: MutableUnit, target: Position, range: Double, task: UnitTask, step: Long): BuildingRouteResolution {
            val map = checkNotNull(stepRuntime.currentScenario).map
            if (worker.birthRemaining > 0f) {
                return BuildingRouteResolution.Ready(
                    BuildingRoute(listOf(target), stepRuntime.plannedKnowledgeRevision(worker), stepRuntime.plannedBuildingRevision(worker)),
                )
            }
            return when (val res = stepRuntime.resolveBudgetedTacticalRoute(
                unit = worker,
                map = map,
                actionId = task.actionId,
                atStep = task.atStep,
                target = target,
                reason = PathSearchReason.CONSTRUCTION_APPROACH,
                executionStep = step,
                targetRange = range,
                isRepair = false,
            )) {
                TacticalRouteResolution.Pending -> BuildingRouteResolution.Pending
                is TacticalRouteResolution.Unreachable -> BuildingRouteResolution.Unreachable
                is TacticalRouteResolution.Ready -> BuildingRouteResolution.Ready(
                    BuildingRoute(res.points, stepRuntime.plannedKnowledgeRevision(worker), stepRuntime.plannedBuildingRevision(worker)),
                )
            }
        }

        override fun construct(
            ownerPlayerId: String,
            typeId: String,
            position: Position,
            nonce: String,
            paidLedger: ProductionLedger,
        ): ConstructionRegistration =
            UnitRegistration.construction(
                stepRuntime.currentStepState,
                checkNotNull(stepRuntime.currentScenario),
                ownerPlayerId,
                typeId,
                position,
                nonce,
                paidLedger,
            )
    }

    fun updateConstruction(worker: MutableUnit, input: Scenario, step: Step) {
        val buildHeadBlueprintId = worker.headTask?.takeIf { it.kind == UnitTaskKind.BUILD }?.blueprintId
        val st = stepRuntime.currentStepState
        val currentBuildingTerrain = st.buildingTerrain?.let { prev ->
            if (buildingTerrainSyncedStep == step.stepIndex &&
                buildingTerrainSyncedState === st &&
                buildingTerrainSyncedEvents == st.pendingEvents.size &&
                buildingTerrainSyncedUnitCount == st.units.size &&
                buildingTerrainSyncedRef === prev
            ) {
                prev
            } else {
                BuildingTerrain.fromLive(input.map, st.units.values, prev).also {
                    st.buildingTerrain = it
                    buildingTerrainSyncedStep = step.stepIndex
                    buildingTerrainSyncedState = st
                    buildingTerrainSyncedEvents = st.pendingEvents.size
                    buildingTerrainSyncedUnitCount = st.units.size
                    buildingTerrainSyncedRef = it
                }
            }
        }
        val frame = BuildingWorkFrame(
            input,
            stepRuntime.currentStepState.units,
            step,
            visionFor(worker.ownerPlayerId),
            buildingWorkAccess,
            stepRuntime.steeringFaultHook,
            buildingTerrain = currentBuildingTerrain,
            spatialIndex = stepRuntime.currentStepState.spatialIndex,
            touchdownBlockerCheck = { w, bpId, pos, def, cells, stepIdx ->
                stepRuntime.checkTouchdownBlockers(w, bpId, pos, def, cells, stepIdx)
            },
        )
        val change = stepRuntime.currentStepState.buildingWork.advanceActivity(worker, frame, checkNotNull(stepRuntime.currentStepState.productionLedger), stepRuntime.currentStepState.ordinaryUpgrades)
        stepRuntime.currentStepState.buildingWork = change.work
        stepRuntime.currentStepState.productionLedger = change.ledger
        stepRuntime.currentStepState.ordinaryUpgrades = change.upgrades
        change.timedOutBlueprintId?.let { timedOutBpId ->
            val state = stepRuntime.currentStepState
            val (nextPool, removed) = state.blueprintPool.removeByIds(worker.ownerPlayerId, setOf(timedOutBpId))
            state.blueprintPool = nextPool
            if (removed.isNotEmpty()) {
                stepRuntime.clearBuilderBlueprintTasks(state, worker.ownerPlayerId, setOf(timedOutBpId))
                for (bp in removed) {
                    state.pendingEvents += Event("blueprint-cancelled", bp.blueprintId)
                }
            }
        }
        change.reclaimedUnitId?.let { id ->
            stepRuntime.currentStepState.hasVisibilityMetadataUnits = true
            val removed = stepRuntime.currentStepState.units.getValue(id)
            val cargoIds = removed.transportState?.passengerIds
            Transport.onRemoved(removed, stepRuntime.currentStepState.units, input.map)
            stepRuntime.currentStepState.spatialIndex.remove(id)
            if (cargoIds != null) {
                for (cid in cargoIds) stepRuntime.currentStepState.units[cid]?.let(stepRuntime.currentStepState.spatialIndex::relocate)
            }
            stepRuntime.currentStepState.missileTargets = stepRuntime.currentStepState.missileTargets?.remove(id)
            stepRuntime.currentStepState.buildingTerrain = BuildingTerrain.fromLive(input.map, stepRuntime.currentStepState.units.values, checkNotNull(stepRuntime.currentStepState.buildingTerrain))
        }
        change.created?.let { created ->
            if (created.definition.building != null) {
                if (stepRuntime.currentStepState.buildingTerrain != null) {
                    stepRuntime.currentStepState.buildingTerrain = BuildingTerrain.fromLive(input.map, stepRuntime.currentStepState.units.values, checkNotNull(stepRuntime.currentStepState.buildingTerrain))
                }
                val createdCells = ConstructionBlueprintPool.footprintCells(input.map, created.position, created.definition).toSet()
                if (stepRuntime.currentStepState.destroyedBuildingLog.hasOwner(created.ownerPlayerId)) {
                    stepRuntime.currentStepState.destroyedBuildingLog =
                        stepRuntime.currentStepState.destroyedBuildingLog.removeOverlappingCells(
                            created.ownerPlayerId,
                            createdCells,
                            input.map,
                            input.unitDefinitions,
                        )
                }
                if (stepRuntime.currentStepState.blueprintPool.hasOwner(created.ownerPlayerId)) {
                    // Attach remaining ordered auto-upgrade chain if the touchdown form is a lower predecessor
                    // than the blueprint's desired target form (`ENG-P024-005` / `ADR-020`).
                    if (buildHeadBlueprintId != null) {
                        val sourceBp = stepRuntime.currentStepState.blueprintPool.get(buildHeadBlueprintId)
                        if (sourceBp != null && sourceBp.ownerPlayerId == created.ownerPlayerId) {
                            val chain = sourceBp.upgradeChainFromRoot
                            val landedIdx = chain.indexOf(created.typeId)
                            if (landedIdx >= 0 && landedIdx < chain.lastIndex) {
                                created.autoUpgradeChain = immutable(chain.subList(landedIdx + 1, chain.size))
                            }
                        }
                    }
                    val toRemove = LinkedHashSet<String>(2)
                    if (buildHeadBlueprintId != null) toRemove.add(buildHeadBlueprintId)
                    for (bp in stepRuntime.currentStepState.blueprintPool.forOwner(created.ownerPlayerId)) {
                        if (bp.blueprintId in toRemove) continue
                        val bpDef = input.unitDefinitions[bp.desiredTypeId] ?: input.unitDefinitions[bp.rootTypeId] ?: continue
                        val bpRootDef = input.unitDefinitions[bp.rootTypeId]
                        val bpCells = ConstructionBlueprintPool.blueprintFootprintCells(input.map, bp.position, bpDef, bpRootDef)
                        if (bpCells.any { it in createdCells }) {
                            toRemove.add(bp.blueprintId)
                        }
                    }
                    if (toRemove.isNotEmpty()) {
                        val (nextPool, _) = stepRuntime.currentStepState.blueprintPool.removeByIds(created.ownerPlayerId, toRemove)
                        stepRuntime.currentStepState.blueprintPool = nextPool
                        val state = stepRuntime.currentStepState
                        for (other in state.units.values) {
                            if (!other.alive || other.ownerPlayerId != created.ownerPlayerId || other.tasks.isEmpty()) continue
                            val tasks = other.tasks
                            if (tasks.none { it.blueprintId in toRemove }) continue
                            val headBlueprintId = tasks[0].blueprintId
                            val headRemovedWithoutConvert = headBlueprintId in toRemove &&
                                !(headBlueprintId == buildHeadBlueprintId && other !== worker)
                            var rebuilt = UnitTaskQueue()
                            for (t in tasks) {
                                if (t.blueprintId in toRemove) {
                                    if (t.blueprintId == buildHeadBlueprintId && other !== worker) {
                                        rebuilt = rebuilt.append(
                                            UnitTask(
                                                kind = UnitTaskKind.CONSTRUCT,
                                                actionId = t.actionId,
                                                targetUnitId = created.unitId,
                                                atStep = t.atStep,
                                            ),
                                        )
                                    }
                                } else {
                                    rebuilt = rebuilt.append(t)
                                }
                            }
                            other.taskQueue = rebuilt
                            if (headBlueprintId in toRemove) {
                                other.resetTouchdownYieldWait()
                            }
                            if (headRemovedWithoutConvert) {
                                state.movePlanning.cancel(other.unitId)
                                state.pendingFlowStart.remove(other.unitId)
                                other.cancelRoute(clearRequested = true)
                                other.constructionElapsed = 0f
                                other.constructionWorking = false
                            }
                        }
                    }
                }
            }
            if (BuildingWork.isReady(created)) {
                if (created.definition.building != null) recordBuildingConstructed(created.ownerPlayerId)
                else recordUnitProduced(created.ownerPlayerId)
                advanceAutoUpgradeChain(created)
            }
        }
        for (ev in change.events) {
            if (ev.kind == "construction-completed" && ev.unitId != null) {
                val built = stepRuntime.currentStepState.units[ev.unitId]
                if (built != null) {
                    if (built.definition.building != null) recordBuildingConstructed(built.ownerPlayerId)
                    else recordUnitProduced(built.ownerPlayerId)
                    advanceAutoUpgradeChain(built)
                }
            }
        }
        stepRuntime.currentStepState.pendingEvents += change.events
    }

    /**
     * Triggers the next ordinary upgrade in [unit.autoUpgradeChain] once the building is completed and
     * idle on upgrades, paying normal upgrade credits and duration (`ENG-P024-005` / `ADR-020`).
     */
    fun advanceAutoUpgradeChain(unit: MutableUnit) {
        val chain = unit.autoUpgradeChain
        if (chain.isEmpty()) return
        if (!unit.alive || unit.reclaimed || !BuildingWork.isReady(unit)) return
        val upgrades = stepRuntime.currentStepState.ordinaryUpgrades
        val ledger = stepRuntime.currentStepState.productionLedger
        if (upgrades == null || ledger == null) {
            unit.autoUpgradeChain = emptyList()
            return
        }
        if (ledger.upgradeQueue(unit.unitId).isNotEmpty()) return
        val nextTypeId = chain[0]
        if (unit.typeId == nextTypeId) {
            unit.autoUpgradeChain = if (chain.size > 1) immutable(chain.subList(1, chain.size)) else emptyList()
            return
        }
        val action = unit.definition.upgrades?.actions?.firstOrNull {
            it.targetTypeId == nextTypeId && it.completionCredits == 0L
        }
        if (action == null) {
            unit.autoUpgradeChain = emptyList()
            return
        }
        when (val result = upgrades.request(unit, action.actionKey, cancel = false, ledger = ledger)) {
            is OrdinaryUpgradeRequest.Accepted -> {
                val events = applyUpgradeChange(result.change)
                unit.autoUpgradeChain = if (chain.size > 1) immutable(chain.subList(1, chain.size)) else emptyList()
                if (events.isNotEmpty()) {
                    stepRuntime.currentStepState.pendingEvents += events
                }
            }
            is OrdinaryUpgradeRequest.Rejected -> {
                // Keep pending chain intact while waiting for sufficient funds; drop on permanent mismatch.
                if (result.error.code != "insufficient-funds") {
                    unit.autoUpgradeChain = emptyList()
                }
            }
        }
    }

    fun applyUpgrade(action: Action, unit: MutableUnit, upgradeId: String, cancel: Boolean): ActionResult {
        if (!cancel && unit.definition.production != null && !BuildingWork.isReady(unit))
            return stepRuntime.rejectAction(action, "factory-under-construction", "The factory must finish construction before accepting an upgrade")
        val upgrades = stepRuntime.currentStepState.ordinaryUpgrades ?: return stepRuntime.rejectAction(action, "cannot-upgrade", "Unit cannot upgrade")
        return when (val result = upgrades.request(unit, upgradeId, cancel, checkNotNull(stepRuntime.currentStepState.productionLedger))) {
            is OrdinaryUpgradeRequest.Rejected -> stepRuntime.rejectAction(action, result.error.code, result.error.message)
            is OrdinaryUpgradeRequest.Accepted -> {
                // Explicit manual upgrade or cancellation supersedes any pending blueprint auto-upgrade chain.
                unit.autoUpgradeChain = emptyList()
                ActionResult.Accepted(action.actionId, applyUpgradeChange(result.change))
            }
        }
    }

    fun applyUpgradeChange(change: OrdinaryUpgradeChange): List<Event> {
        stepRuntime.currentStepState.ordinaryUpgrades = change.upgrades
        stepRuntime.currentStepState.productionLedger = change.ledger
        return change.events
    }

    fun advanceIncome(unit: MutableUnit, delta: Float) {
        val income = unit.definition.income ?: return
        unit.incomeElapsed += delta
        require(unit.incomeElapsed.isFinite()) { "Income elapsed time must remain finite" }
        if (unit.incomeElapsed > income.period - .1f) {
            unit.incomeElapsed -= income.period
            val mult = stepRuntime.currentStepState.matchRuntime?.incomeMultiplier
                ?: stepRuntime.currentScenario?.matchRulesContract?.incomeMultiplier
                ?: 1.0f
            val effectiveCredits = if (income.credits > 0f && mult != 1.0f) income.credits * mult else income.credits
            require(effectiveCredits.isFinite() && effectiveCredits >= 0f) { "Effective income credits must remain finite" }
            stepRuntime.currentStepState.productionLedger = checkNotNull(stepRuntime.currentStepState.productionLedger).creditIncome(unit.ownerPlayerId, effectiveCredits)
            if (effectiveCredits > 0f) {
                recordIncomeCredits(unit.ownerPlayerId, effectiveCredits.toDouble())
            }
        }
    }

    fun advanceUpgrade(unit: MutableUnit) {
        if (unit.definition.upgrades == null) return
        val upgrades = stepRuntime.currentStepState.ordinaryUpgrades ?: return
        val defBefore = unit.definition
        val events = applyUpgradeChange(upgrades.advance(unit, checkNotNull(stepRuntime.currentStepState.productionLedger)))
        if (events.isNotEmpty()) {
            stepRuntime.currentStepState.pendingEvents += events
        }
        if (unit.definition !== defBefore) {
            stepRuntime.currentStepState.spatialIndex.relocate(unit)
        }
    }

    fun applyProduction(action: Action, unit: MutableUnit, typeId: String, nonce: String?): ActionResult {
        if (unit.definition.production == null) return stepRuntime.rejectAction(action, "cannot-produce", "Unit cannot produce")
        val exitProfile = unit.definition.production?.exitProfile
        if (unit.definition.productionRequiresCompletedConstruction && !BuildingWork.isReady(unit))
            return stepRuntime.rejectAction(
                action,
                "factory-under-construction",
                if (exitProfile == FactoryExitProfile.NATIVE_AIR)
                    "The air factory must finish construction before accepting production"
                else "The factory must finish construction before accepting production",
            )
        val ledger = checkNotNull(stepRuntime.currentStepState.productionLedger) { "A production world requires its registered ledger" }
        val change = if (nonce != null) ledger.enqueue(unit.unitId, typeId, nonce) else ledger.cancel(unit.unitId, typeId)
        return when (change) {
            is ProductionChange.Accepted -> {
                stepRuntime.currentStepState.productionLedger = change.ledger
                ActionResult.Accepted(
                    action.actionId,
                    listOf(Event(if (nonce != null) "production-queued" else "production-cancelled", unit.unitId)),
                )
            }
            is ProductionChange.Rejected -> when (change.error) {
                ProductionError.UNKNOWN_FACTORY, ProductionError.INACTIVE_FACTORY ->
                    error("An authorized live producer must have an active ledger registration")
                ProductionError.INVALID_TYPE -> stepRuntime.rejectAction(action, "unsupported-production-type", "Unit cannot produce this type")
                ProductionError.INVALID_NONCE -> stepRuntime.rejectAction(action, "invalid-unit-nonce", "Unit nonce must be 32 lowercase hexadecimal characters")
                ProductionError.DUPLICATE_NONCE -> stepRuntime.rejectAction(action, "duplicate-unit-nonce", "Unit nonce has already been used")
                ProductionError.INSUFFICIENT_FUNDS -> stepRuntime.rejectAction(action, "insufficient-funds", "Insufficient funds")
                ProductionError.EMPTY_QUEUE -> stepRuntime.rejectAction(action, "empty-production-queue", "No matching production item is queued")
            }
        }
    }

    fun advanceProduction(factory: MutableUnit, input: Scenario) {
        val ledger = checkNotNull(stepRuntime.currentStepState.productionLedger)
        val production = checkNotNull(factory.definition.production)
        val mobile = production.exitProfile == FactoryExitProfile.AUTHORED_MOBILE
        val map = if (mobile) stepRuntime.currentStepState.buildingTerrain?.collisionMap ?: input.map else input.map
        val tick = ledger.advance(factory.unitId, production.speedMultiplier, Transport.allowsProductionCompletion(factory, stepRuntime.currentStepState.units)) { type ->
            !mobile || FactoryExit.mobileBirth(factory, input.unitDefinitions.getValue(type), map) != null
        }
        stepRuntime.currentStepState.productionLedger = tick.ledger
        tick.completed?.let { completed ->
            UnitRegistration.produced(stepRuntime.currentStepState, input, factory, completed, map, stepRuntime.world)
            recordUnitProduced(factory.ownerPlayerId)
        }
    }

    fun unitActionQueue(unit: MutableUnit): List<PendingUnitAction> =
        if (unit.definition.production != null) checkNotNull(stepRuntime.currentStepState.productionLedger).actionQueue(unit.unitId)
        else unit.customActionState.queue

    fun unitActionHead(unit: MutableUnit): PendingUnitAction? =
        if (unit.definition.production != null) checkNotNull(stepRuntime.currentStepState.productionLedger).actionAtHead(unit.unitId)
        else unit.customActionState.queue.firstOrNull()

    /** Only the factory ledger persists work order; the action executor borrows its projection inside this candidate. */
    inline fun <T> withUnitActionQueue(unit: MutableUnit, operation: () -> T): T {
        if (unit.definition.production == null) return operation()
        check(unit.customActionState.queue.isEmpty())
        val initialQueue = unitActionQueue(unit)
        if (initialQueue.isNotEmpty()) {
            unit.customActionState = unit.customActionState.copy(queue = initialQueue)
        }
        val result = operation()
        val afterQueue = unit.customActionState.queue
        if (initialQueue.isNotEmpty() || afterQueue.isNotEmpty()) {
            stepRuntime.currentStepState.productionLedger = checkNotNull(stepRuntime.currentStepState.productionLedger).replaceActions(unit.unitId, afterQueue)
            unit.customActionState = unit.customActionState.copy(queue = emptyList())
        }
        return result
    }

    private var suppressStatsDuringEliminationSweep: Boolean = false

    val isMatchFinished: Boolean
        get() = stepRuntime.currentStepState.matchRuntime?.let { it.publishMatchOutcome && it.outcomeKind != MatchOutcomeKind.ONGOING } == true

    fun isPlayerEliminated(playerId: String): Boolean =
        stepRuntime.currentStepState.matchRuntime?.let {
            it.publishMatchOutcome && it.participants[playerId]?.status == MatchPlayerStatus.ELIMINATED
        } == true

    fun canPlayerSurrender(playerId: String): Boolean {
        val runtime = stepRuntime.currentStepState.matchRuntime ?: return false
        if (!runtime.publishMatchOutcome || runtime.winMode == MatchWinMode.SANDBOX) return false
        if (runtime.outcomeKind != MatchOutcomeKind.ONGOING) return false
        val stats = runtime.participants[playerId] ?: return false
        return stats.status == MatchPlayerStatus.ACTIVE
    }

    fun initializeMatchRuntime(input: Scenario) {
        val contract = input.matchRulesContract
        val participants = LinkedHashMap<String, MutablePlayerMatchStats>()
        val teamKeys = LinkedHashSet<String>()
        for (player in input.players) {
            if (!isParticipantPlayer(player)) continue
            val tKey = normalizedTeamKey(player)
            teamKeys += tKey
            participants[player.playerId] = MutablePlayerMatchStats(
                playerId = player.playerId,
                teamId = player.teamId,
                normalizedTeamKey = tKey,
            )
        }
        stepRuntime.currentStepState.matchRuntime = MatchRuntimeState(
            publishMatchOutcome = contract != null,
            winMode = contract?.winMode ?: MatchWinMode.SANDBOX,
            incomeMultiplier = contract?.incomeMultiplier ?: 1.0f,
            initialDistinctTeamCount = teamKeys.size,
            participants = participants,
        )
    }

    private fun recordUnitProduced(ownerPlayerId: String) {
        val stats = stepRuntime.currentStepState.matchRuntime?.participants?.get(ownerPlayerId) ?: return
        stats.unitsProduced += 1
    }

    internal fun recordBuildingConstructedFromAssist(ownerPlayerId: String) {
        recordBuildingConstructed(ownerPlayerId)
    }

    private fun recordBuildingConstructed(ownerPlayerId: String) {
        val stats = stepRuntime.currentStepState.matchRuntime?.participants?.get(ownerPlayerId) ?: return
        stats.buildingsConstructed += 1
    }

    private fun recordIncomeCredits(ownerPlayerId: String, credits: Double) {
        val stats = stepRuntime.currentStepState.matchRuntime?.participants?.get(ownerPlayerId) ?: return
        stats.totalIncomeCredits += credits
    }

    fun onUnitDestroyed(victim: MutableUnit, killerPlayerId: String?) {
        if (suppressStatsDuringEliminationSweep || victim.attachment != null) return
        val runtime = stepRuntime.currentStepState.matchRuntime ?: return
        val input = stepRuntime.currentScenario ?: return
        val victimStats = runtime.participants[victim.ownerPlayerId]
        if (victimStats != null) {
            victimStats.unitsLost += 1
        }
        if (killerPlayerId != null && killerPlayerId != victim.ownerPlayerId && !areAllies(input, victim.ownerPlayerId, killerPlayerId)) {
            runtime.participants[killerPlayerId]?.let { it.unitsKilled += 1 }
        }
    }

    fun surrenderPlayer(
        playerId: String,
        executionStep: Long,
        executionTime: Double,
        immediateBetweenSteps: Boolean,
    ): List<Event> {
        val runtime = stepRuntime.currentStepState.matchRuntime ?: return emptyList()
        if (!runtime.publishMatchOutcome || runtime.winMode == MatchWinMode.SANDBOX || runtime.outcomeKind != MatchOutcomeKind.ONGOING) {
            return emptyList()
        }
        val stats = runtime.participants[playerId] ?: return emptyList()
        if (stats.status != MatchPlayerStatus.ACTIVE) return emptyList()
        val events = mutableListOf<Event>()
        eliminateSinglePlayer(runtime, stats, MatchEliminationReason.SURRENDERED, executionStep, immediateBetweenSteps, events)
        settleOverallOutcome(runtime, executionStep, executionTime, events = events)
        return events
    }

    fun evaluateStepRules(stepIndex: Long, nextTime: Double) {
        val runtime = stepRuntime.currentStepState.matchRuntime ?: return
        if (!runtime.publishMatchOutcome || runtime.winMode == MatchWinMode.SANDBOX || runtime.outcomeKind != MatchOutcomeKind.ONGOING) {
            return
        }
        val input = checkNotNull(stepRuntime.currentScenario)
        var activeParticipantCount = 0
        for (stats in runtime.participants.values) {
            if (stats.status == MatchPlayerStatus.ACTIVE) activeParticipantCount++
        }
        val survivingPlayers = survivingPlayersScratch
        val newlyEliminated = newlyEliminatedScratch
        survivingPlayers.clear()
        newlyEliminated.clear()
        try {
            if (activeParticipantCount > 0) {
                for (unit in stepRuntime.currentStepState.units.values) {
                    if (!unit.alive || unit.reclaimed || unit.attachment != null) continue
                    val ownerId = unit.ownerPlayerId
                    if (ownerId in survivingPlayers) continue
                    val ownerStats = runtime.participants[ownerId]
                    if (ownerStats == null || ownerStats.status != MatchPlayerStatus.ACTIVE) continue
                    val qualifies = when (runtime.winMode) {
                        MatchWinMode.STANDARD -> {
                            if (!BuildingWork.isReady(unit) || !isStandardSurvivalDefinition(unit.definition)) {
                                false
                            } else {
                                val carrierId = unit.carriedBy
                                if (carrierId == null) {
                                    true
                                } else {
                                    val carrier = stepRuntime.currentStepState.units[carrierId]
                                    carrier != null && carrier.alive && !carrier.reclaimed && areAllies(input, ownerId, carrier.ownerPlayerId)
                                }
                            }
                        }
                        MatchWinMode.ELIMINATION -> {
                            val carrierId = unit.carriedBy
                            if (carrierId == null) true
                            else stepRuntime.currentStepState.units[carrierId]?.let { it.alive && !it.reclaimed } == true
                        }
                        MatchWinMode.SANDBOX -> true
                    }
                    if (qualifies) {
                        survivingPlayers.add(ownerId)
                        if (survivingPlayers.size >= activeParticipantCount) break
                    }
                }
            }
            for (stats in runtime.participants.values) {
                if (stats.status != MatchPlayerStatus.ACTIVE) continue
                if (stats.playerId !in survivingPlayers) {
                    val reason = if (runtime.winMode == MatchWinMode.STANDARD) {
                        MatchEliminationReason.LOST_SURVIVAL_PIVOT
                    } else {
                        MatchEliminationReason.ELIMINATED_ALL_UNITS
                    }
                    newlyEliminated += stats to reason
                }
            }
            if (newlyEliminated.isEmpty() && runtime.initialDistinctTeamCount < 2) return
            if (newlyEliminated.isEmpty()) {
                // Fast zero-allocation ongoing check: if >=2 distinct active teams remain, match continues unchanged.
                activeTeamsScratch.clear()
                for (stats in runtime.participants.values) {
                    if (stats.status == MatchPlayerStatus.ACTIVE) {
                        activeTeamsScratch.add(stats.normalizedTeamKey)
                        if (activeTeamsScratch.size >= 2) return
                    }
                }
            }
            val events = ArrayList<Event>(newlyEliminated.size * 2 + 2)
            for (i in 0 until newlyEliminated.size) {
                val (stats, reason) = newlyEliminated[i]
                eliminateSinglePlayer(runtime, stats, reason, stepIndex, immediateBetweenSteps = false, outEvents = events)
            }
            settleOverallOutcome(runtime, stepIndex, nextTime, events = events)
            if (events.isNotEmpty()) {
                stepRuntime.currentStepState.pendingEvents += events
            }
        } finally {
            survivingPlayers.clear()
            newlyEliminated.clear()
            activeTeamsScratch.clear()
        }
    }

    private fun eliminateSinglePlayer(
        @Suppress("UNUSED_PARAMETER") runtime: MatchRuntimeState,
        stats: MutablePlayerMatchStats,
        reason: MatchEliminationReason,
        stepIndex: Long,
        immediateBetweenSteps: Boolean,
        outEvents: MutableList<Event>,
    ) {
        val playerId = stats.playerId
        stats.status = MatchPlayerStatus.ELIMINATED
        stats.eliminationReason = reason
        stats.eliminatedAtStep = stepIndex
        val removedScheduled = stepRuntime.currentStepState.scheduledActions.filter { it.actorPlayerId == playerId }
        for (act in removedScheduled) stepRuntime.currentStepState.scheduledActionGroups.remove(act)
        stepRuntime.currentStepState.scheduledActions.removeAll { it.actorPlayerId == playerId }
        stepRuntime.currentStepState.blueprintPool = stepRuntime.currentStepState.blueprintPool.removeOwner(playerId)
        stepRuntime.currentStepState.destroyedBuildingLog = stepRuntime.currentStepState.destroyedBuildingLog.removeOwner(playerId)

        val input = checkNotNull(stepRuntime.currentScenario)
        val prevSuppress = suppressStatsDuringEliminationSweep
        suppressStatsDuringEliminationSweep = true
        try {
            val fieldUnits = stepRuntime.currentStepState.units.values.filter {
                it.ownerPlayerId == playerId && it.alive && !it.reclaimed && it.attachment == null && it.carriedBy == null
            }
            for (unit in fieldUnits) {
                if (!unit.alive) continue
                if (unit.transportState != null && NautilusMotion.slowDeath(unit)) {
                    val cargoIds = unit.transportState?.passengerIds
                    Transport.onRemoved(unit, stepRuntime.currentStepState.units, input.map)
                    if (cargoIds != null) {
                        for (cid in cargoIds) {
                            if (stepRuntime.currentStepState.units[cid]?.nativeTransportPlacement == true) {
                                stepRuntime.currentStepState.hasVisibilityMetadataUnits = true
                                break
                            }
                        }
                    }
                }
                unit.deathPending = false
                if (unit.health != null) unit.health = 0.0 else unit.destroyedWithoutHealth = true
                stepRuntime.processDeath(unit, killerPlayerId = null)
            }
            val residualCarriedOrPending = stepRuntime.currentStepState.units.values.filter {
                it.ownerPlayerId == playerId && it.alive && !it.reclaimed && it.attachment == null
            }
            for (unit in residualCarriedOrPending) {
                if (unit.carriedBy != null) {
                    Transport.onRemoved(unit, stepRuntime.currentStepState.units, input.map)
                    if (unit.nativeTransportPlacement) stepRuntime.currentStepState.hasVisibilityMetadataUnits = true
                }
                unit.deathPending = false
                if (unit.health != null) unit.health = 0.0 else unit.destroyedWithoutHealth = true
                stepRuntime.processDeath(unit, killerPlayerId = null)
            }
            UnitAttachments.settleLifecycle(stepRuntime.currentStepState, input)
            stepRuntime.currentStepState.missileTargets = stepRuntime.currentStepState.missileTargets?.refresh(stepRuntime.orderedUnits())
        } finally {
            suppressStatsDuringEliminationSweep = prevSuppress
        }

        if (immediateBetweenSteps) {
            prepareAutomaticKnowledge()?.let(::commitAutomaticKnowledge)
            val bld = prepareBuildings(stepRuntime.currentStepState.automaticVisionSnapshots)
            if (bld != null) {
                commitBuildings(bld)
            } else {
                stepRuntime.currentStepState.buildingTerrain?.let { prev ->
                    stepRuntime.currentStepState.buildingTerrain = BuildingTerrain.fromLive(input.map, stepRuntime.currentStepState.units.values, prev)
                }
            }
        }

        if (reason == MatchEliminationReason.SURRENDERED) {
            outEvents += Event("player-surrendered", playerId)
        }
        outEvents += Event("player-eliminated", playerId)
    }

    private fun settleOverallOutcome(
        runtime: MatchRuntimeState,
        stepIndex: Long,
        simTime: Double,
        events: MutableList<Event>,
    ) {
        if (runtime.outcomeKind != MatchOutcomeKind.ONGOING) return
        val active = runtime.participants.values.filter { it.status == MatchPlayerStatus.ACTIVE }
        if (active.isEmpty()) {
            runtime.outcomeKind = MatchOutcomeKind.DRAW
            runtime.winningTeamId = null
            runtime.winningPlayerIds = emptySet()
            runtime.finishedAtStep = stepIndex
            runtime.finishedAtTime = simTime
            stepRuntime.currentStepState.scheduledActions.clear()
            events += Event("match-ended", null)
            return
        }
        // Single-team openings automatically act as no-auto-victory so 1-team setups never auto-win on tick 0.
        if (runtime.initialDistinctTeamCount < 2) return
        val activeTeams = active.mapTo(LinkedHashSet()) { it.normalizedTeamKey }
        if (activeTeams.size == 1) {
            val winnerKey = activeTeams.single()
            val teamMembers = runtime.participants.values
                .filter { it.normalizedTeamKey == winnerKey }
                .mapTo(LinkedHashSet()) { it.playerId }
            val displayTeam = active.first().teamId ?: active.first().playerId
            runtime.outcomeKind = MatchOutcomeKind.TEAM_VICTORY
            runtime.winningTeamId = displayTeam
            runtime.winningPlayerIds = teamMembers
            runtime.finishedAtStep = stepIndex
            runtime.finishedAtTime = simTime
            stepRuntime.currentStepState.scheduledActions.clear()
            events += Event("match-ended", displayTeam)
        }
    }

    companion object {
        /** Namespace is a fixed public content capability, never a query of live factories or queues. */
        fun productionNamespaceEnabled(input: Scenario): Boolean =
            input.unitDefinitions.values.any { it.production != null }

        fun constructionNamespaceEnabled(input: Scenario): Boolean =
            input.unitDefinitions.values.any { it.builder != null || it.maintenance != null }

        internal fun isParticipantPlayer(player: Player): Boolean =
            !player.playerId.equals("neutral", ignoreCase = true) &&
                !player.teamId.equals("neutral", ignoreCase = true)

        internal fun normalizedTeamKey(player: Player): String =
            player.teamId?.takeIf { it.isNotBlank() }?.let { "team:$it" } ?: "solo:${player.playerId}"

        internal fun areAllies(input: Scenario, playerA: String, playerB: String): Boolean {
            if (playerA == playerB) return true
            val pA = input.players.firstOrNull { it.playerId == playerA } ?: return false
            val pB = input.players.firstOrNull { it.playerId == playerB } ?: return false
            val tA = pA.teamId?.takeIf { it.isNotBlank() && !it.equals("neutral", ignoreCase = true) } ?: return false
            return tA == pB.teamId
        }

        /**
         * Matches original `outpost.ini` (`fogOfWarSightRangeWhileNotBuilt: 15`): incomplete buildings
         * cannot grant high-range watchtower/radar vision before construction finishes.
         */
        internal const val UNDER_CONSTRUCTION_BUILDING_SIGHT_CAP: Int = 15

        internal fun effectiveFogSightRange(unit: MutableUnit): Int {
            val fullSight = unit.definition.fogOfWarSightRange
            if (fullSight <= 0) return 0
            return if (unit.definition.building != null && unit.constructionProgress < 1f) {
                minOf(fullSight, UNDER_CONSTRUCTION_BUILDING_SIGHT_CAP)
            } else {
                fullSight
            }
        }

        internal fun isStandardSurvivalDefinition(def: UnitDefinition): Boolean =
            def.production != null || def.builder != null || def.id.equals("commandCenter", ignoreCase = true)
    }
}

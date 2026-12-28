package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.AutomaticVision
import com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge
import com.rustedwarfare.reforge.core.knowledge.QuantizedVisionSource
import com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask
import com.rustedwarfare.reforge.core.knowledge.VisionGeometry
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.navigation.movementBlocked
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Incremental automatic fog-of-war vision projection, fog building ghost advancement, and
 * per-player building knowledge committer extracted from [MatchRuleEngine].
 */
internal class FogVisionAndBuildingKnowledgeCommitter(private val stepRuntime: StepRuntimeAccess) {
    private class CachedUnitVision(
        val sourceKey: String,
        var owner: String,
        var subWorldId: String,
        var xBits: Long,
        var yBits: Long,
        var radius: Int,
        var geometry: VisionGeometry,
        var quantized: QuantizedVisionSource?,
    )

    private var cachedBuildingTruthForMasks: BuildingTerrain? = null
    private var cachedBuildingKnowledgeMap: Map<String, BuildingKnowledge>? = null
    private var cachedBuildingVisibilityMasks: LongArray? = null
    private var cachedBuildingMaskWordsPerPlayer: Int = 0
    private var cachedStaticGroundMap: MapDefinition? = null
    private var cachedStaticGroundGids: IntArray? = null
    private var cachedRouteTypesDefsRef: Map<String, UnitDefinition>? = null
    private var cachedNonLandNonAirRouteTypes: List<MovementType>? = null
    private val quantizedScratch = ArrayList<QuantizedVisionSource>()
    private val sourceIds = ArrayList<String>()
    private val unitVisionCache = HashMap<String, CachedUnitVision>()
    private var buildingMaskScratch: LongArray = LongArray(0)
    private var buildingChangedSeatsScratch: BooleanArray = BooleanArray(0)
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
        quantizedScratch.clear()
        sourceIds.clear()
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
        val activeUnitsForBuildings = PlayableZoneRuntime.activeUnitsForBuildingTerrain(
            input.map,
            stepRuntime.currentStepState.units,
        )
        val truth = BuildingTerrain.fromLive(input.map, activeUnitsForBuildings, old)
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

    private fun resolveUnitQuantizedVision(
        unit: MutableUnit,
        radius: Int,
        geometry: VisionGeometry,
        subWorldId: String,
    ): CachedUnitVision {
        val xBits = unit.position.x.toRawBits()
        val yBits = unit.position.y.toRawBits()
        val cached = unitVisionCache[unit.unitId]
        if (cached != null &&
            cached.subWorldId == subWorldId &&
            cached.geometry == geometry &&
            cached.xBits == xBits &&
            cached.yBits == yBits &&
            cached.radius == radius &&
            cached.owner == unit.ownerPlayerId
        ) {
            return cached
        }
        val computed = QuantizedVisionSource.fromCoordinates(
            owner = unit.ownerPlayerId,
            worldX = unit.position.x,
            worldY = unit.position.y,
            radiusTiles = radius,
            geometry = geometry,
        )
        if (cached != null) {
            cached.owner = unit.ownerPlayerId
            cached.subWorldId = subWorldId
            cached.xBits = xBits
            cached.yBits = yBits
            cached.radius = radius
            cached.geometry = geometry
            if (cached.quantized != computed) cached.quantized = computed
            return cached
        }
        val created = CachedUnitVision(
            sourceKey = "u:${unit.unitId}",
            owner = unit.ownerPlayerId,
            subWorldId = subWorldId,
            xBits = xBits,
            yBits = yBits,
            radius = radius,
            geometry = geometry,
            quantized = computed,
        )
        unitVisionCache[unit.unitId] = created
        return created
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
        val prevById = prevVisionState?.sourcesById
        if (prevSnapshots != null && prevById != null && state.temporaryVision.isEmpty() &&
            prevVisionState.geometry == geometry &&
            prevVisionState.players == input.players &&
            prevVisionState.sharing == rules.shareAlliedVision
        ) {
            val sight = state.scriptEdges?.sightCaches?.get(state.activeSubWorldId)
            var sameTargets = sight != null && sight.matches(state, input.map)
            var matchedOldCount = 0
            var anyDiff = false
            for (unit in stepRuntime.currentStepState.units.values) {
                if (sameTargets) sameTargets = checkNotNull(sight).unchanged(unit, state)
                if (!unit.alive || unit.carriedBy != null) continue
                if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isSystemNeutral(unit.ownerPlayerId) &&
                    unit.ownerPlayerId !in oldStores
                ) continue
                if (PlayableZoneRuntime.isUnitDormant(unit, stepRuntime.currentStepState.units, input.map)) continue
                val radius = MatchRuleEngine.effectiveFogSightRange(unit)
                if (radius <= 0) continue
                val entry = resolveUnitQuantizedVision(unit, radius, geometry, state.activeSubWorldId)
                val qs = entry.quantized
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
                return buildUnchangedKnowledgeCommit(input, rules, oldStores, prevSnapshots, prevVisionState, state, sameTargets)
            }
        }
        val expectedCount = stepRuntime.currentStepState.units.size + state.temporaryVision.size
        val quantized = quantizedScratch.also { it.clear() }
        sourceIds.clear()
        for (unit in stepRuntime.currentStepState.units.values) {
            if (!unit.alive || unit.carriedBy != null) continue
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isSystemNeutral(unit.ownerPlayerId) &&
                unit.ownerPlayerId !in oldStores
            ) continue
            if (PlayableZoneRuntime.isUnitDormant(unit, stepRuntime.currentStepState.units, input.map)) continue
            val radius = MatchRuleEngine.effectiveFogSightRange(unit)
            if (radius <= 0) continue
            val entry = resolveUnitQuantizedVision(unit, radius, geometry, state.activeSubWorldId)
            val qs = entry.quantized
            if (qs != null) {
                quantized.add(qs)
                sourceIds.add(entry.sourceKey)
            }
        }
        val tempVision = state.temporaryVision
        for (ti in 0 until tempVision.size) {
            val temp = tempVision[ti]
            val qs = QuantizedVisionSource.fromCoordinates(temp.owner, temp.position.x, temp.position.y, 15, geometry)
            if (qs != null) {
                quantized.add(qs)
                sourceIds.add("t:$ti")
            }
        }
        val vision = AutomaticVision.projectPreQuantized(
            previous = prevVisionState,
            geometry = geometry,
            epoch = 0L,
            players = input.players,
            quantized = quantized,
            sharing = rules.shareAlliedVision,
            sourcesById = FrozenRows.snapshot(prevById, sourceIds, quantized, (expectedCount * 4) / 3 + 4),
        )
        if (prevSnapshots != null && vision.state === prevVisionState) {
            return buildUnchangedKnowledgeCommit(input, rules, oldStores, prevSnapshots, vision.state, state)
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
                    for (change in next.changes) {
                        if (change.after.visible && (
                                (change.before.lastKnownBlocked != true && change.after.lastKnownBlocked == true) ||
                                    cachedGTypes.any { type ->
                                        val beforeBlocked = if (TerrainLayerBlockMask.hasMask(change.beforeLayerMask)) {
                                            TerrainLayerBlockMask.isBlocked(change.beforeLayerMask, type)
                                        } else {
                                            change.before.movementBlocked(type, input.map.tileSets)
                                        }
                                        val afterBlocked = if (TerrainLayerBlockMask.hasMask(change.afterLayerMask)) {
                                            TerrainLayerBlockMask.isBlocked(change.afterLayerMask, type)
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
            return AutomaticKnowledgeCommit(nextStores, frozenViews, discoveries, vision.state, frozenChanged, nextGhosts, input.map)
        } catch (failure: Exception) {
            nextStores.values.forEach { it.close() }
            throw failure
        }
    }

    private fun buildUnchangedKnowledgeCommit(
        input: Scenario,
        rules: com.rustedwarfare.reforge.core.knowledge.KnowledgeRules,
        oldStores: Map<String, PlayerTerrainKnowledge>,
        prevSnapshots: Map<String, VisionSnapshot>,
        visionState: com.rustedwarfare.reforge.core.knowledge.AutomaticVisionState,
        state: StepState,
        sameTargets: Boolean = false,
    ): AutomaticKnowledgeCommit {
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
            return AutomaticKnowledgeCommit(nextStores, prevSnapshots, emptyMap(), visionState, fogBuildingGhosts = nextGhosts,
                sightMap = if (sameTargets) null else input.map)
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

    fun visionFor(playerId: String): VisionSnapshot? {
        val snaps = stepRuntime.currentStepState.automaticVisionSnapshots ?: return null
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isSystemNeutral(playerId)) {
            return snaps[playerId]
        }
        return snaps.getValue(playerId)
    }

    fun isVisibleTo(playerId: String, storedPosition: Position, nativeTransportPlacement: Boolean = false): Boolean {
        val map = checkNotNull(stepRuntime.currentScenario).map
        val position = Transport.queryPosition(storedPosition, nativeTransportPlacement, map)
        if (!PlayableZoneRuntime.isPositionPlayable(position, map)) return false
        val view = visionFor(playerId) ?: return true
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
}

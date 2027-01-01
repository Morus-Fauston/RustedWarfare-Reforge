package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.observeStages
import com.rustedwarfare.reforge.core.content.BomberRules
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.KnowledgeException
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import java.util.Collections
import java.util.IdentityHashMap
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Deep module owning lazy world-observation materialization ([LazyObservationPayload]),
 * deferred-window aggregation, per-player [PlayerObservationProjector] caches, and
 * post-match full-map authorization checks (`ENG-P024-001` / `ADR-015` / `ADR-020`).
 */
internal class WorldObservationBuilder(private val context: SimulationContext) {
    private val playerObservationProjectors = mutableMapOf<String, PlayerObservationProjector>()
    private val spectatorFullMapProjectors = mutableMapOf<String, PlayerObservationProjector>()
    private val spectatorBuildings = mutableMapOf<String, SpectatorBuildingSnapshot>()
    var materializedObservationCount: Long = 0L
        private set

    internal fun reset() {
        playerObservationProjectors.clear()
        spectatorFullMapProjectors.clear()
        spectatorBuildings.clear()
    }

    internal val isPureAiSpectatorScenario: Boolean
        get() {
            val input = context.currentScenario ?: return false
            if (input.players.isEmpty()) return false
            return input.players.none { it.control == PlayerControl.LOCAL }
        }

    private val aiDirectObserver = AiSeatDirectObserver(context) { world, input, playerId ->
        val subWid = context.currentStepState.activeSubWorldId
        val isMulti = context.rootScenario?.isMultiWorld == true
        val cacheKey = if (isMulti) "$subWid::$playerId" else playerId
        playerObservationProjectors[cacheKey] ?: PlayerObservationProjector(
            world = world,
            scenario = input,
            playerId = playerId,
            subWorldId = subWid,
            filterBySubWorld = isMulti,
        ).also {
            playerObservationProjectors[cacheKey] = it
        }
    }

    internal fun observeAiSeatDirectly(
        world: WorldHandle,
        input: Scenario,
        playerId: String,
        baseline: PublicationWindow.Baseline,
        reclaimedOwners: Map<String, String>,
    ): PlayerObservation = if (input.unitDefinitions.values.any { it.buildOptions.isNotEmpty() || it.placementRules.isNotEmpty() } ||
        context.currentStepState.attachedUnitIds.any { id ->
        context.units[id]?.attachment?.slot?.policy != null
    }) observePlayer(world, playerId, context.currentStepState.activeSubWorldId, internalAi = true) else aiDirectObserver.observeAiSeatDirectly(
        world = world,
        input = input,
        playerId = playerId,
        baseline = baseline,
        reclaimedOwners = reclaimedOwners,
    )

    fun observe(): Observation {
        check(!context.isClosed) { "Simulation is closed" }
        return context.currentStepState.publication.observe(this)
    }

    fun observePlayer(world: WorldHandle, playerId: String): PlayerObservation {
        context.checkKnowledgeWorld(world)
        val root = checkNotNull(context.rootScenario)
        val access = context.currentStepState.accessFor(root, playerId)
        return observePlayer(world, playerId, access.redirects[root.defaultWorldId] ?: root.defaultWorldId.takeIf { it in access.labels }
            ?: access.labels.keys.first())
    }

    fun observePlayer(world: WorldHandle, playerId: String, subWorldId: String, internalAi: Boolean = false): PlayerObservation {
        context.checkKnowledgeWorld(world)
        val root = checkNotNull(context.rootScenario)
        var declared = false
        for (i in 0 until root.players.size) {
            if (root.players[i].playerId == playerId) {
                declared = true
                break
            }
        }
        if (!declared) {
            throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        }
        if (context.currentStepState.subWorlds?.get(subWorldId)?.destroyed == true) {
            throw KnowledgeException("unavailable-world", "Stage has ended")
        }
        val swScenario = context.subWorldCoordinator.scenarioViewFor(subWorldId)
        if (!internalAi && root.isMultiWorld && subWorldId !in context.currentStepState.accessFor(root, playerId).labels) {
            throw KnowledgeException("unauthorized-sub-world", "Sub-world unavailable to player")
        }
        val published = observe()
        val observation = published.forStage(subWorldId)
        return context.subWorldCoordinator.withMountedSubWorld(subWorldId) {
            observePlayerWithBaseline(
                world = world,
                input = swScenario,
                playerId = playerId,
                observation = observation,
                committed = if (context.committedObservation === published) observation else context.committedObservation,
                owners = null,
                reclaimedOwners = null,
                nativeTransportPlacements = null,
                subWorldId = subWorldId,
                filterBySubWorld = root.isMultiWorld,
            )
        }
    }

    private fun Observation.forStage(id: String): Observation {
        val state = context.currentStepState
        if (state.subWorlds?.get(id)?.sleeping != true) return this
        val payload = buildWorldObservationPayload(checkNotNull(context.rootScenario), state, simulationTime, id)
        return withStagePayload(payload)
    }

    internal fun buildActionResultOwners(
        observation: Observation,
        committed: Observation?,
    ): IdentityHashMap<ActionResult, String> {
        val owners = IdentityHashMap<ActionResult, String>()
        committed?.actionResults?.let { committedResults ->
            for (i in 0 until committedResults.size) {
                val result = committedResults[i]
                context.actionResultOwners[result]?.let { owners[result] = it }
            }
        }
        val obsResults = observation.actionResults
        for (i in 0 until obsResults.size) {
            val result = obsResults[i]
            context.actionResultOwners[result]?.let { owners[result] = it }
        }
        return owners
    }

    internal fun buildUnitVisibilityMetadata(): Pair<Map<String, String>, Set<String>> {
        if (!context.currentStepState.hasVisibilityMetadataUnits) {
            return EMPTY_VISIBILITY_METADATA
        }
        var reclaimedOwners: LinkedHashMap<String, String>? = null
        var nativeTransportPlacements: HashSet<String>? = null
        for (unit in context.units.values) {
            if (unit.reclaimed) {
                val map = reclaimedOwners ?: LinkedHashMap<String, String>().also { reclaimedOwners = it }
                map[unit.unitId] = unit.ownerPlayerId
            }
            if (unit.nativeTransportPlacement) {
                val set = nativeTransportPlacements ?: HashSet<String>().also { nativeTransportPlacements = it }
                set.add(unit.unitId)
            }
        }
        if (reclaimedOwners == null && nativeTransportPlacements == null) {
            context.currentStepState.hasVisibilityMetadataUnits = false
            return EMPTY_VISIBILITY_METADATA
        }
        return (reclaimedOwners ?: emptyMap()) to (nativeTransportPlacements ?: emptySet())
    }

    private companion object {
        val EMPTY_VISIBILITY_METADATA: Pair<Map<String, String>, Set<String>> = emptyMap<String, String>() to emptySet()
        val EMPTY_UNMODIFIABLE_POSITIONS: List<Position> = Collections.unmodifiableList(ArrayList(0))
    }

    internal fun observePlayerWithBaseline(
        world: WorldHandle,
        input: Scenario,
        playerId: String,
        observation: Observation,
        committed: Observation?,
        owners: IdentityHashMap<ActionResult, String>?,
        reclaimedOwners: Map<String, String>?,
        nativeTransportPlacements: Set<String>?,
        subWorldId: String = input.defaultWorldId,
        filterBySubWorld: Boolean = false,
    ): PlayerObservation {
        val vision = context.automaticVisionSnapshots?.getValue(playerId)
        val knowledge = context.knowledgeStores?.getValue(playerId)?.snapshot(world)
        val bldKnow = context.buildingKnowledge[playerId]
        val buildingRevision = bldKnow?.revision ?: -1L
        val actionRevision = context.playerActionRevisions[playerId] ?: 0L
        val blueprintPool = context.currentStepState.blueprintPool
        val destroyedLog = context.currentStepState.destroyedBuildingLog
        val fogGhosts = context.currentStepState.fogBuildingGhosts
        val blueprintRevision = blueprintPool.revision
        val destroyedBuildingRevision = destroyedLog.revision
        val fogBuildingGhostRevision = fogGhosts.revision
        val cohortMissionRevision = context.currentStepState.cohortMissions.revisionForPlayer(playerId)
        val playableZoneMask = input.map.playableZoneMask
        val playableZoneRevision = playableZoneMask?.revision ?: -1L
        val tileDeltaTable = context.currentStepState.tileDeltaTable
        val extrasSig = PlayerObservationProjectorExtras.extrasSignature(
            tileDeltaTable.revision,
            context.currentStepState.dynamicRules,
            context.currentStepState.recentAuthoritativeMessages,
            playerId,
        )
        val projectorKey = if (filterBySubWorld) "$subWorldId::$playerId" else playerId
        val existingProjector = playerObservationProjectors[projectorKey]?.takeIf {
            it.bakedTileDeltaRevision == input.map.tileDeltaRevision
        }
        if (existingProjector != null && !filterBySubWorld && context.currentStepState.displays.isEmpty() && context.currentStepState.buttons.isEmpty()) {
            existingProjector.cachedIfUnchanged(
                observation = observation,
                committed = committed,
                hasVision = vision != null,
                visionEpoch = vision?.epoch ?: 0L,
                hasKnowledge = knowledge != null,
                knowledgeRevision = knowledge?.revision ?: 0L,
                buildingRevision = buildingRevision,
                actionRevision = actionRevision,
                blueprintRevision = blueprintRevision,
                destroyedBuildingRevision = destroyedBuildingRevision,
                fogBuildingGhostRevision = fogBuildingGhostRevision,
                cohortMissionRevision = cohortMissionRevision,
                playableZoneRevision = playableZoneRevision,
                extrasSignature = extrasSig,
                balanceRevision = context.currentStepState.balanceRevision,
            )?.let { return it }
        }
        val projector = existingProjector ?: PlayerObservationProjector(
            world = world,
            scenario = input,
            playerId = playerId,
            subWorldId = subWorldId,
            filterBySubWorld = filterBySubWorld,
        ).also {
            playerObservationProjectors[projectorKey] = it
        }
        val resolvedOwners = owners ?: buildActionResultOwners(observation, committed)
        val resolvedMeta = if (reclaimedOwners != null && nativeTransportPlacements != null) {
            reclaimedOwners to nativeTransportPlacements
        } else {
            buildUnitVisibilityMetadata()
        }
        val extras = PlayerObservationProjectorExtras.project(
            input = input,
            displays = MarkerDisplayState.project(context, playerId, subWorldId),
            buttons = ButtonDisplayState.project(context, playerId, subWorldId),
            stages = if (filterBySubWorld) context.observeStages(world, playerId) else StageDirectory.EMPTY,
            viewerPlayerId = playerId,
            knowledge = knowledge,
            tileDeltaTable = tileDeltaTable,
            dynamicRules = context.currentStepState.dynamicRules,
            pendingMessages = context.currentStepState.recentAuthoritativeMessages,
        )
        val frame = PlayerObservationFrame(
            observation,
            committed,
            vision,
            knowledge,
            actionRevision,
            context.hasAdvanced,
            resolvedOwners,
            resolvedMeta.first,
            resolvedMeta.second,
            buildingRevision = buildingRevision,
            authorizedBuildings = bldKnow,
            blueprintRevision = blueprintRevision,
            ownBlueprints = blueprintPool.forOwner(playerId),
            destroyedBuildingRevision = destroyedBuildingRevision,
            ownDestroyedBuildings = destroyedLog.forOwner(playerId),
            fogBuildingGhostRevision = fogBuildingGhostRevision,
            rememberedBuildings = fogGhosts.forViewer(playerId),
            cohortMissionRevision = cohortMissionRevision,
            ownCohortMissions = context.currentStepState.cohortMissions.summariesForPlayer(playerId),
            ownUnitCohortMissionIds = context.currentStepState.cohortMissions.unitMissionMapForPlayer(playerId),
            playableZoneMask = playableZoneMask,
            extras = extras,
            customResources = context.currentStepState.resourceObservations(playerId),
        )
        return projector.observe(frame).also { projector.recordExtrasSignature(extrasSig, context.currentStepState.balanceRevision) }
    }

    /**
     * Read-only post-match full-map replay observation (`ENG-P018-004` / `ADR-015`).
     * Strictly throws if the match has not reached a terminal outcome, physically preventing
     * mid-match eliminated players (e.g. 2v2 eliminated teammate) from unlocking enemy fog.
     */
    fun observePostMatchFullMap(world: WorldHandle, viewerPlayerId: String): PlayerObservation {
        context.checkKnowledgeWorld(world)
        val root = checkNotNull(context.rootScenario)
        return observePostMatchFullMap(world, viewerPlayerId, root.defaultWorldId)
    }

    fun observePostMatchFullMap(world: WorldHandle, viewerPlayerId: String, subWorldId: String): PlayerObservation {
        context.checkKnowledgeWorld(world)
        val root = checkNotNull(context.rootScenario)
        if (root.players.none { it.playerId == viewerPlayerId }) {
            throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        }
        if (!context.matchRules.isMatchFinished) {
            throw IllegalStateException("POST_MATCH_REPLAY_FORBIDDEN: Match is still ongoing (ADR-015)")
        }
        if (context.currentStepState.subWorlds?.get(subWorldId)?.destroyed == true) {
            throw KnowledgeException("unavailable-world", "Stage has ended")
        }
        val swScenario = context.subWorldCoordinator.scenarioViewFor(subWorldId)
        return context.subWorldCoordinator.withMountedSubWorld(subWorldId) {
            projectFullMapObservation(
                world = world,
                input = swScenario,
                viewerPlayerId = viewerPlayerId,
                reuseSpectatorCache = false,
                subWorldId = subWorldId,
                filterBySubWorld = root.isMultiWorld,
            )
        }
    }

    /**
     * Real-time full-map no-fog observation strictly gated to pure all-AI offline spectator
     * matches (zero [PlayerControl.LOCAL] seats) or finished matches (`ENG-P024-009` / `ADR-015`).
     * Any match containing an active [PlayerControl.LOCAL] seat throws immediately before reading
     * unauthorized world state.
     */
    fun observeSpectatorFullMap(world: WorldHandle, viewerPlayerId: String? = null): PlayerObservation {
        context.checkKnowledgeWorld(world)
        val root = checkNotNull(context.rootScenario)
        return observeSpectatorFullMap(world, viewerPlayerId, root.defaultWorldId)
    }

    fun observeSpectatorFullMap(world: WorldHandle, viewerPlayerId: String? = null, subWorldId: String): PlayerObservation {
        context.checkKnowledgeWorld(world)
        val root = checkNotNull(context.rootScenario)
        val hasLocalHuman = root.players.any { it.control == PlayerControl.LOCAL }
        if (hasLocalHuman && !context.matchRules.isMatchFinished && !context.isReplayWorld) {
            throw IllegalStateException("SPECTATOR_FULL_MAP_FORBIDDEN: Match has active human player (ADR-015)")
        }
        val effectiveViewerId = if (viewerPlayerId != null) {
            if (root.players.none { it.playerId == viewerPlayerId }) {
                throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
            }
            viewerPlayerId
        } else {
            SimulationContext.SPECTATOR_VIEWER_ID
        }
        if (context.currentStepState.subWorlds?.get(subWorldId)?.destroyed == true) {
            throw KnowledgeException("unavailable-world", "Stage has ended")
        }
        val swScenario = context.subWorldCoordinator.scenarioViewFor(subWorldId)
        return context.subWorldCoordinator.withMountedSubWorld(subWorldId) {
            projectFullMapObservation(
                world = world,
                input = swScenario,
                viewerPlayerId = effectiveViewerId,
                reuseSpectatorCache = true,
                subWorldId = subWorldId,
                filterBySubWorld = root.isMultiWorld,
            )
        }
    }

    /**
     * Authoritative per-second credits income for [playerId], summing all alive ready income-bearing
     * units owned by [playerId] with the active match `incomeMultiplier`.
     * Single source of truth shared with [observeSpectatorScoreboard].
     */
    fun observePlayerIncomePerSecond(
        world: WorldHandle,
        playerId: String,
        viewerPlayerId: String = playerId,
    ): Double {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.rootScenario)
        val hasLocalHuman = input.players.any { it.control == PlayerControl.LOCAL }
        val hasFog = input.automaticVision != null ||
            context.knowledgeRules != null ||
            context.automaticVisionSnapshots != null ||
            context.knowledgeStores != null
        if (hasLocalHuman && !context.matchRules.isMatchFinished && !context.isReplayWorld && hasFog) {
            val viewerSeat = input.players.firstOrNull { it.playerId == viewerPlayerId }
            if (viewerSeat == null || viewerSeat.control != PlayerControl.LOCAL || viewerPlayerId != playerId) {
                throw IllegalStateException(
                    "PLAYER_INCOME_QUERY_FORBIDDEN: Unauthorized mid-match fog income query for '$playerId' by '$viewerPlayerId'",
                )
            }
        }
        val incomeMult = activeIncomeMultiplier(input)
        val rootState = context.currentStepState
        var total = 0.0
        SubWorldStateMount.forEachSubWorldUnits(rootState) { wid, unitsMap ->
            if (rootState.subWorlds?.get(wid)?.frozen == true) return@forEachSubWorldUnits
            val slotState = rootState.subWorlds?.get(wid)?.state ?: rootState
            val baseMap = input.subWorld(wid)?.map ?: input.map
            val activeMask = slotState.playableZoneMask ?: baseMap.playableZoneMask
            val tw = baseMap.tileWidth
            val th = baseMap.tileHeight
            for (unit in unitsMap.values) {
                if (!unit.alive || unit.ownerPlayerId != playerId) continue
                if (PlayableZoneRuntime.isUnitDormant(unit, unitsMap, activeMask, tw, th)) continue
                total += unitNetIncomePerSecond(unit, incomeMult)
            }
        }
        return total
    }

    private fun activeIncomeMultiplier(input: Scenario): Float =
        context.currentStepState.matchRuntime?.incomeMultiplier
            ?: input.matchRulesContract?.incomeMultiplier
            ?: 1.0f

    private fun unitNetIncomePerSecond(unit: MutableUnit, incomeMult: Float): Double {
        val inc = unit.definition.income ?: return 0.0
        if (inc.period <= 0f || !BuildingWork.isReady(unit)) return 0.0
        val eff = if (inc.credits > 0f && incomeMult != 1.0f) inc.credits * incomeMult else inc.credits
        return eff.toDouble() * (60.0 / inc.period.toDouble())
    }

    /**
     * Read-only economy and army comparison scoreboard strictly gated to pure all-AI offline
     * spectator matches (zero [PlayerControl.LOCAL] seats) or finished matches (`ENG-P024-009` / `ADR-015`).
     */
    fun observeSpectatorScoreboard(world: WorldHandle): List<SpectatorPlayerSummary> {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.currentScenario)
        val hasLocalHuman = input.players.any { it.control == PlayerControl.LOCAL }
        if (hasLocalHuman && !context.matchRules.isMatchFinished && !context.isReplayWorld) {
            throw IllegalStateException("SPECTATOR_SCOREBOARD_FORBIDDEN: Match has active human player (ADR-015)")
        }
        val participants = input.players.filterNot {
            com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(it.playerId)
        }
        if (participants.isEmpty()) return emptyList()

        val mobileCounts = LinkedHashMap<String, Int>(participants.size * 2)
        val buildingCounts = LinkedHashMap<String, Int>(participants.size * 2)
        val incomePerSec = LinkedHashMap<String, Double>(participants.size * 2)
        for (p in participants) {
            mobileCounts[p.playerId] = 0
            buildingCounts[p.playerId] = 0
            incomePerSec[p.playerId] = 0.0
        }
        val incomeMult = activeIncomeMultiplier(input)
        SubWorldStateMount.forEachSubWorldUnits(context.currentStepState) { wid, unitsMap ->
            if (context.currentStepState.subWorlds?.get(wid)?.frozen == true) return@forEachSubWorldUnits
            for (unit in unitsMap.values) {
                if (!unit.alive) continue
                val owner = unit.ownerPlayerId
                if (owner !in mobileCounts) continue
                if (unit.definition.building != null) {
                    buildingCounts[owner] = (buildingCounts[owner] ?: 0) + 1
                } else {
                    mobileCounts[owner] = (mobileCounts[owner] ?: 0) + 1
                }
                val unitInc = unitNetIncomePerSecond(unit, incomeMult)
                if (unitInc != 0.0) {
                    incomePerSec[owner] = (incomePerSec[owner] ?: 0.0) + unitInc
                }
            }
        }
        val ledger = context.productionLedger
        val preciseBalances = ledger?.rawPreciseBalances
        val intBalances = ledger?.balances
        val matchStats = context.currentStepState.matchRuntime?.participants
        val out = ArrayList<SpectatorPlayerSummary>(participants.size)
        for (p in participants) {
            val pid = p.playerId
            val credits = preciseBalances?.get(pid)?.toLong()
                ?: intBalances?.get(pid)
                ?: input.economyContract?.initialBalances?.get(pid)
                ?: 0L
            val mob = mobileCounts[pid] ?: 0
            val bld = buildingCounts[pid] ?: 0
            val status = matchStats?.get(pid)?.status
            val eliminated = status == MatchPlayerStatus.ELIMINATED || (status == null && mob + bld == 0)
            out += SpectatorPlayerSummary(
                playerId = pid,
                teamId = p.teamId,
                credits = credits,
                incomePerSecond = incomePerSec[pid] ?: 0.0,
                mobileUnitCount = mob,
                buildingCount = bld,
                totalAliveCount = mob + bld,
                eliminated = eliminated,
            )
        }
        return Collections.unmodifiableList(out)
    }

    private fun projectFullMapObservation(
        world: WorldHandle,
        input: Scenario,
        viewerPlayerId: String,
        reuseSpectatorCache: Boolean,
        subWorldId: String = input.defaultWorldId,
        filterBySubWorld: Boolean = false,
    ): PlayerObservation {
        val published = observe()
        val observation = published.forStage(subWorldId)
        val committed = if (context.committedObservation === published) observation else context.committedObservation
        val buildings = spectatorBuildings.getOrPut(subWorldId) { SpectatorBuildingSnapshot() }
        val fullMapBuildings = buildings.resolve(context.buildingTerrain)
        val fullMapBuildingRev = buildings.revision
        val isNeutralSpectator = viewerPlayerId == SimulationContext.SPECTATOR_VIEWER_ID
        val actionRevision = if (isNeutralSpectator) 0L else (context.playerActionRevisions[viewerPlayerId] ?: 0L)
        val blueprintPool = context.currentStepState.blueprintPool
        val destroyedLog = context.currentStepState.destroyedBuildingLog
        val blueprintRevision = if (isNeutralSpectator) 0L else blueprintPool.revision
        val destroyedBuildingRevision = if (isNeutralSpectator) 0L else destroyedLog.revision
        val cohortMissionRevision = if (isNeutralSpectator) 0L else context.currentStepState.cohortMissions.revisionForPlayer(viewerPlayerId)
        val playableZoneMask = input.map.playableZoneMask
        val playableZoneRevision = playableZoneMask?.revision ?: -1L
        val tileDeltaTable = context.currentStepState.tileDeltaTable
        val viewerIdOrNull = if (isNeutralSpectator) null else viewerPlayerId
        val extrasSig = PlayerObservationProjectorExtras.extrasSignature(
            tileDeltaTable.revision,
            context.currentStepState.dynamicRules,
            context.currentStepState.recentAuthoritativeMessages,
            viewerIdOrNull,
        )
        val cacheKey = if (filterBySubWorld) "$subWorldId::$viewerPlayerId" else viewerPlayerId

        if (reuseSpectatorCache && !filterBySubWorld && context.currentStepState.displays.isEmpty() && context.currentStepState.buttons.isEmpty()) {
            val existing = spectatorFullMapProjectors[cacheKey]?.takeIf {
                it.bakedTileDeltaRevision == input.map.tileDeltaRevision
            }
            if (existing != null) {
                existing.cachedIfUnchanged(
                    observation = observation,
                    committed = committed,
                    hasVision = false,
                    visionEpoch = 0L,
                    hasKnowledge = false,
                    knowledgeRevision = 0L,
                    buildingRevision = fullMapBuildingRev,
                    actionRevision = actionRevision,
                    blueprintRevision = blueprintRevision,
                    destroyedBuildingRevision = destroyedBuildingRevision,
                    cohortMissionRevision = cohortMissionRevision,
                    playableZoneRevision = playableZoneRevision,
                    extrasSignature = extrasSig,
                    balanceRevision = context.currentStepState.balanceRevision,
                )?.let { return it }
            }
        }

        val owners = buildActionResultOwners(observation, committed)
        val meta = buildUnitVisibilityMetadata()
        val extras = PlayerObservationProjectorExtras.project(
            input = input,
            viewerPlayerId = viewerIdOrNull,
            displays = MarkerDisplayState.project(context, null, subWorldId),
            buttons = ButtonDisplayState.project(context, null, subWorldId),
            stages = if (filterBySubWorld) context.observeStages(world, null) else StageDirectory.EMPTY,
            knowledge = null,
            tileDeltaTable = tileDeltaTable,
            dynamicRules = context.currentStepState.dynamicRules,
            pendingMessages = context.currentStepState.recentAuthoritativeMessages,
        )
        val frame = PlayerObservationFrame(
            current = observation,
            committed = committed,
            vision = null,
            knowledge = null,
            actionRevision = actionRevision,
            hasAdvanced = context.hasAdvanced,
            resultOwners = owners,
            reclaimedOwners = meta.first,
            nativeTransportPlacements = meta.second,
            buildingRevision = fullMapBuildingRev,
            authorizedBuildings = fullMapBuildings,
            blueprintRevision = blueprintRevision,
            ownBlueprints = if (isNeutralSpectator) {
                ConstructionBlueprintPool.EMPTY_UNMODIFIABLE_BLUEPRINTS
            } else {
                blueprintPool.forOwner(viewerPlayerId)
            },
            destroyedBuildingRevision = destroyedBuildingRevision,
            ownDestroyedBuildings = if (isNeutralSpectator) {
                DestroyedBuildingLog.EMPTY_UNMODIFIABLE_RECORDS
            } else {
                destroyedLog.forOwner(viewerPlayerId)
            },
            cohortMissionRevision = cohortMissionRevision,
            ownCohortMissions = if (isNeutralSpectator) {
                emptyList()
            } else {
                context.currentStepState.cohortMissions.summariesForPlayer(viewerPlayerId)
            },
            ownUnitCohortMissionIds = if (isNeutralSpectator) {
                emptyMap()
            } else {
                context.currentStepState.cohortMissions.unitMissionMapForPlayer(viewerPlayerId)
            },
            playableZoneMask = playableZoneMask,
            extras = extras,
            customResources = if (isNeutralSpectator) emptyList() else context.currentStepState.resourceObservations(viewerPlayerId),
        )
        val projector = if (reuseSpectatorCache) {
            spectatorFullMapProjectors[cacheKey]?.takeIf {
                it.bakedTileDeltaRevision == input.map.tileDeltaRevision
            } ?: PlayerObservationProjector(
                world = world,
                scenario = input,
                playerId = viewerPlayerId,
                spectatorIncludeAllQueues = true,
                subWorldId = subWorldId,
                filterBySubWorld = filterBySubWorld,
            ).also {
                spectatorFullMapProjectors[cacheKey] = it
            }
        } else {
            PlayerObservationProjector(
                world = world,
                scenario = input,
                playerId = viewerPlayerId,
                spectatorIncludeAllQueues = true,
                subWorldId = subWorldId,
                filterBySubWorld = filterBySubWorld,
            )
        }
        return projector.observe(frame).also { projector.recordExtrasSignature(extrasSig, context.currentStepState.balanceRevision) }
    }

    internal fun projectorCacheHitsForTest(playerId: String): Long =
        playerObservationProjectors[playerId]?.cacheHits ?: 0L

    internal fun projectorFullProjectionsForTest(playerId: String): Long =
        playerObservationProjectors[playerId]?.fullProjections ?: 0L

    internal fun materializeRetainedSnapshotsBeforeInPlaceMutation() {
        if (context.aiSession.inAiBatchSubmission) return
        context.currentStepState.publication.materializeRetained()
    }

    internal fun makeObservation(
        observedStep: Long,
        observedTime: Double,
        advanced: Boolean,
        observedRevision: Long,
        includeDeferredWindow: Boolean = true,
        includeCurrentPending: Boolean = true,
        drainDeferredWindow: Boolean = true,
        registerUnmaterialized: Boolean = true,
    ): Observation {
        val currentScenario = checkNotNull(context.rootScenario)
        val capturedState = context.currentStepState
        val contents = capturedState.publication.contents(
            observedStep, includeDeferredWindow, includeCurrentPending, drainDeferredWindow,
        )
        val gen = context.currentWorldGeneration
        lateinit var obsRef: Observation
        val ledger = capturedState.productionLedger
        val lazyCombat = currentScenario.combatContract?.let {
            CombatObservation(capturedState.combatFrame, capturedState.nextObjectId) {
                checkNotNull(obsRef.ensureMaterialized().combat).weapons
            }
        }
        val lazyEconomy = ledger?.let {
            EconomyObservation(it.rawPreciseBalances) {
                checkNotNull(obsRef.ensureMaterialized().economy)
            }
        }
        val lazyProduction = ledger?.let {
            ProductionObservation(capturedState.lastBirthSerial) {
                checkNotNull(obsRef.ensureMaterialized().production).units
            }
        }
        val lazyUpgrades = capturedState.ordinaryUpgrades?.let {
            UpgradeObservation {
                checkNotNull(obsRef.ensureMaterialized().upgrades).queues
            }
        }
        val lazyConstruction = if (MatchRuleEngine.constructionNamespaceEnabled(currentScenario)) {
            ConstructionObservation(capturedState.buildingWork.clock) {
                checkNotNull(obsRef.ensureMaterialized().construction)
            }
        } else null

        obsRef = Observation(
            sampleId = "${currentScenario.scenarioId}:$gen:${if (advanced) "step$observedStep" else "initial"}:$observedRevision",
            worldId = "${currentScenario.scenarioId}:$gen",
            scenarioId = currentScenario.scenarioId,
            stepIndex = observedStep,
            simulationTime = observedTime,
            events = contents.events,
            actionResults = contents.results,
            projectileEvents = contents.projectiles,
            soundTriggers = contents.sounds,
            combat = lazyCombat,
            economy = lazyEconomy,
            production = lazyProduction,
            upgrades = lazyUpgrades,
            construction = lazyConstruction,
            timedSoundTriggers = contents.timedSounds,
            matchOutcome = capturedState.matchRuntime?.observe(),
            cohortMissionEvents = contents.missions,
        ) {
            buildWorldObservationPayload(currentScenario, capturedState, observedTime)
        }
        if (registerUnmaterialized) capturedState.publication.retain(obsRef)
        return obsRef
    }

    private fun buildWorldObservationPayload(
        currentScenario: Scenario,
        capturedState: StepState,
        observedTime: Double,
        inspection: String? = null,
    ): LazyObservationPayload {
        materializedObservationCount++
        val swMap = capturedState.subWorlds
        val stateUnits: Map<String, MutableUnit>
        val allProjectiles: List<MutableProjectile>
        val allWreckDeathSteps: Map<String, Long>
        if (swMap == null) {
            stateUnits = capturedState.units
            allProjectiles = capturedState.projectiles
            allWreckDeathSteps = capturedState.wreckDeathSteps
        } else {
            SubWorldStateMount.syncMounted(capturedState)
            val combinedUnits = LinkedHashMap<String, MutableUnit>()
            val combinedProjectiles = ArrayList<MutableProjectile>()
            val combinedWrecks = LinkedHashMap<String, Long>()
            for (slot in swMap.values) {
                if (inspection == null && slot.frozen || inspection != null && inspection != slot.worldId) continue
                combinedUnits.putAll(slot.state.units)
                combinedProjectiles.addAll(slot.state.projectiles)
                combinedWrecks.putAll(slot.state.wreckDeathSteps)
            }
            stateUnits = combinedUnits
            allProjectiles = combinedProjectiles
            allWreckDeathSteps = combinedWrecks
        }
        val ordered = stateUnits.values
        val ledger = capturedState.productionLedger
        fun actionQueueFor(unit: MutableUnit): List<PendingUnitAction> =
            if (unit.definition.production != null) checkNotNull(ledger).actionQueue(unit.unitId)
            else unit.customActionState.queue

        val placementTags = currentScenario.unitDefinitions.values.asSequence().flatMap { it.placementRules.asSequence() }
            .flatMap { it.tags.asSequence() }.toSet()
        val unitObs = ordered.filter { !it.reclaimed }.sortedBy { it.unitId }.map { unit ->
            val unitState = swMap?.get(unit.worldId)?.state ?: capturedState
            val unitMap = if (swMap != null) currentScenario.mapForWorld(unit.worldId) else currentScenario.map
            val attachments = UnitAttachments.overview(unitState, unit)
            val stats = unitState.slots.overlay(unit)?.stats
            UnitObservation(
                unitId = unit.unitId,
                ownerPlayerId = unit.ownerPlayerId,
                typeId = unit.typeId,
                position = unit.position,
                heading = unit.heading,
                speed = unit.speed,
                angularVelocity = unit.angularVelocity,
                moveTarget = unit.moveTarget,
                pathPoints = if (unit.pathPoints.isEmpty()) EMPTY_UNMODIFIABLE_POSITIONS else immutable(unit.pathPoints),
                movementState = unit.movementState,
                health = if (unit.health == Double.MIN_VALUE) 0.0 else unit.health,
                maxHealth = stats?.maxHp ?: unit.definition.maximumHealth,
                sitePaidCredits = unitState.buildingWork.payments[unit.unitId]?.credits,
                modifiedStats = if (unit.effectiveStats == null || stats == null ||
                    unitState.slots.overlay(unit)?.patches?.isEmpty() != false) null else UnitPanelStats(
                    stats.armour ?: unit.definition.durability?.armor?.reduction ?: 0.0,
                    stats.taken, unitState.slots.damageFactor(unit),
                    unit.definition.combat?.shootDelay?.times(stats.fireRate),
                    unit.definition.combat?.let { UnitCombat.range(unit) },
                    UnitLocomotion.effectiveMaximumSpeed(unit, UnitLocomotion.movement(unit)),
                    stats.sight ?: unit.definition.fogOfWarSightRange,
                ),
                visualOverrides = visualSample(unitState, currentScenario, unit, stats?.displayName),
                buildGates = ModBuildOrders.gates(unitState, currentScenario, unit),
                placementTags = if (placementTags.isEmpty()) null else unitState.slots.overlay(unit)?.tags?.let {
                    java.util.Collections.unmodifiableSet(it.intersect(placementTags))
                },
                shield = if (stats?.maxShield != null) ShieldObservation(unit.shield, stats.maxShield.toFloat(), unit.shieldDisplayDamage)
                    else unit.definition.shield?.let { ShieldObservation(unit.shield, it.maximum, unit.shieldDisplayDamage) },
                energy = unit.energyLimit.takeIf { it > 0f }?.let { EnergyObservation(unit.energy, it, unit.energyRecharging) },
                unitActions = UnitAttachments.menu(unitState, currentScenario, unit, unitState.modMenu(unit, currentScenario, attachments?.let { UnitAttachments.observe(unitState, unit, it, observedTime) }
                    ?: NuclearOrdnance.observe(unit, nukesEnabled = currentScenario.nukesEnabled)
                    ?: CustomUnitActions.observe(unit, capturedState.actionClock, currentScenario, actionQueueFor(unit), observedTime))),
                nuclearDoors = unit.definition.nuclearSilo?.let { unit.ordnance.doors },
                attachment = unit.attachment?.let {
                    val empty = unit.definition.attachmentModule?.empty == true
                    AttachedUnitObservation(it.parentId, it.slot.number, empty, it.slot.policy?.bottom == true,
                        (it.slot.policy?.attackable ?: !empty) && it.slot.policy?.untargetable != true,
                        it.slot.policy?.unselectable == false, it.slot.policy?.lockLegs == true, it.slot.policy?.top == true,
                        it.slot.policy?.visible != false)
                },
                attachmentOverview = attachments,
                factoryRally = unit.factoryRally.takeIf { unit.definition.production?.rallyEnabled == true && unit.alive },
                submarine = if (SubmarineMotion.isSubmersible(unit.definition)) SubmarineObservation(
                    unit.submarineSurfaceIntent,
                    unit.submarineVerticalSpeed,
                    UnitLocomotion.isSubmerged(unit),
                    unit.submarineSurfacePresentation,
                    UnitLocomotion.movement(unit).moveSpeed,
                    if (unit.definition.combat != null) UnitCombat.range(unit) else 0.0,
                ) else null,
                amphibiousJet = AmphibiousJetMotion.observation(unit, unitMap),
                carriedBy = unit.carriedBy,
                transport = Transport.observe(unit, unitState.units,Transport.permitsUnload(unit,unitState,if (unitMap === currentScenario.map || unit.definition.transportSettings?.conditions == null) currentScenario else currentScenario.copy(map=unitMap))),
                transportExit = unit.transportExit,
                alive = unit.alive,
                attackTargetId = when (unit.tasks.firstOrNull()?.kind) {
                    UnitTaskKind.PATROL -> unit.primaryCombatTargetId
                    UnitTaskKind.ATTACK_MOVE, UnitTaskKind.GUARD -> unit.tacticalCombatTargetId
                    else -> unit.attackCommand?.targetUnitId
                },
                turretHeading = unit.combat?.turretHeading ?: unit.heading,
                cooldown = unit.combat?.cooldown,
                height = unit.height,
                pointDefense = unit.pointDefense?.let { PointDefenseObservation(it.energy, it.exhausted) },
                tasks = unit.tasks,
                moveArrival = unit.moveArrival,
                cohortEscortYielding = unit.cohortEscortYielding,
                holdPosition = unit.holdPosition,
                factoryExitPhasing = unit.factoryExitPhasing,
                constructionProgress = unit.constructionProgress,
                mechPose = MechMotion.pose(unit),
                waterPose = if (unit.definition.movement.type == MovementType.WATER && unit.definition.fixedUnderwaterTarget == null)
                    WaterPose(unit.bodyReversing, unit.sinkSpeed, unit.waterSettled) else null,
                hoverPose = if (unit.definition.movement.hover != null) HoverPose(unit.flightVelocity, unit.heightPhase) else null,
                flightPose = if (unit.definition.movement.type == MovementType.AIR && unit.amphibiousState == null) FlightPose(
                    unit.flightVelocity,
                    unit.height,
                    unit.heightPhase,
                    unit.rotorPhase,
                    ScreenPlane.normalize(unit.heading + unit.rotorPhase),
                    unit.rotorHeightOffset,
                    if (unit.definition.afterburn != null || BomberRules.supports(unit.definition)) FlightFallPose(
                        unit.sinkSpeed,
                        unit.flightLanded,
                        unit.flightLandedInWater,
                        unit.waterSettled,
                    ) else null,
                ) else null,
                constructionTargetId = unit.tasks.firstOrNull()?.takeIf {
                    unit.alive && unit.constructionWorking && (it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM) &&
                        unitState.units[it.targetUnitId]?.alive == true
                }?.targetUnitId,
                diedAtStep = if (!unit.alive) allWreckDeathSteps[unit.unitId] else null,
                worldId = unit.worldId,
            )
        }

        val reclaimedUnitIds = if (currentScenario.maintenanceContract != null ||
            currentScenario.unitDefinitions.values.any { it.maintenance != null }
        ) ordered.filter { unit -> unit.reclaimed }.map { unit -> unit.unitId }.sorted() else null

        val projectileObs = allProjectiles.map(context.combat::projectileObservation)
        val economyObs = ledger?.observe()
        val incomeObs = ordered.filter { it.definition.income != null }.map {
            IncomeStateObservation(it.unitId, it.incomeElapsed)
        }
        val upgradesObs = capturedState.ordinaryUpgrades?.observe(checkNotNull(ledger))
        val constructionObs = if (MatchRuleEngine.constructionNamespaceEnabled(currentScenario)) ConstructionObservation(
            capturedState.buildingWork.clock,
            ordered.filter { it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) }.map {
                ConstructedBuildingObservation(it.unitId, checkNotNull(it.objectId), it.updateKey, it.constructionProgress)
            },
            ordered.filter { !it.reclaimed && (it.definition.builder != null || it.definition.maintenance != null) }.map {
                ConstructionWorkerObservation(
                    it.unitId,
                    it.constructionElapsed,
                    it.constructionRetryTime,
                    it.constructionPreparation,
                    it.constructionWorking,
                    it.previousWorkTargetActive,
                    it.singleNodePathCount,
                    it.logicalRequestX,
                    it.logicalRequestY,
                    it.movementRequested,
                    Collections.unmodifiableList(it.pendingPathNodeCounts.toList()),
                    Collections.unmodifiableList(it.consumedPathNodeCounts.toList()),
                    it.qBeforeDispatch,
                )
            },
            capturedState.buildingWork.nonces,
        ) else null

        val productionObs = ledger?.let {
            ProductionObservation(
                capturedState.lastBirthSerial,
                ordered.mapNotNull { unit ->
                    unit.producerId?.let { producer ->
                        ProducedUnitObservation(unit.unitId, checkNotNull(unit.objectId), unit.updateKey, producer, unit.birthRemaining)
                    }
                },
            )
        }

        val combatObs = currentScenario.combatContract?.let {
            CombatObservation(
                capturedState.combatFrame,
                capturedState.nextObjectId,
                ordered.flatMap { unit ->
                    val slots = unit.namedWeaponSlots
                    if (slots != null) {
                        val assembly = checkNotNull(unit.definition.combat).weaponAssembly
                        val assembled = assembly.slots
                        List(slots.size) { i ->
                            NamedWeaponRuntime.observationSlot(unit, assembly, assembled[i], slots[i])
                        }
                    } else listOfNotNull(
                        unit.combat?.let {
                            UnitWeaponObservation(
                                unit.unitId,
                                checkNotNull(unit.objectId),
                                it.randomCounter,
                                it.offset,
                                it.targetId,
                                it.angularVelocity,
                                OrdinaryWeapon.pivot(unit),
                                OrdinaryWeapon.muzzle(unit),
                                it.cooldown,
                                it.oddShot,
                                idle = WeaponIdleObservation(
                                    it.idleBaseHeading,
                                    it.idleTimer,
                                    it.idleOffset,
                                    it.idleDirection,
                                    it.idleReached,
                                    it.idleHold,
                                ),
                            )
                        },
                    )
                },
            )
        }

        return LazyObservationPayload(
            units = unitObs,
            projectiles = projectileObs,
            combat = combatObs,
            economy = economyObs,
            production = productionObs,
            upgrades = upgradesObs,
            construction = constructionObs,
            incomeStates = incomeObs,
            reclaimedUnitIds = reclaimedUnitIds,
        )
    }
}

package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.knowledge.KnowledgeException
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge
import com.rustedwarfare.reforge.core.navigation.PathSearchRollback
import com.rustedwarfare.reforge.core.sim.Action
import com.rustedwarfare.reforge.core.sim.CancelBlueprintAction
import com.rustedwarfare.reforge.core.sim.EnvelopeMode
import com.rustedwarfare.reforge.core.sim.EraseDestroyedRecordAction
import com.rustedwarfare.reforge.core.sim.ExpediteBlueprintAction
import com.rustedwarfare.reforge.core.sim.PlaceBlueprintAction
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RebuildDestroyedAction
import com.rustedwarfare.reforge.core.sim.ReleaseRallyAction
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.WorldHandle
import com.rustedwarfare.reforge.core.sim.combat.MissileTargetIndex
import com.rustedwarfare.reforge.core.sim.economy.UnitRegistration
import com.rustedwarfare.reforge.core.sim.units.UnitAttachments

/**
 * Coordinates multi-world (`worlds[]`) lifecycle, pre-allocated per-sub-world [Scenario] views,
 * sub-world mounting, `wake_on_enter` dormancy checks, and action world-routing so
 * [SimulationContext] and [SimulationStepRunner] stay concise (`ENG-P039-003`).
 */
internal class SubWorldRuntimeCoordinator(private val context: SimulationContext) {
    private var rootScenarioRef: Scenario? = null
    private var subWorldScenarioViews: LinkedHashMap<String, Scenario> = linkedMapOf()
    internal var mountedScenarioView: Scenario? = null
        private set

    internal val rootScenario: Scenario?
        get() = rootScenarioRef

    internal val isMultiWorld: Boolean
        get() = rootScenarioRef?.isMultiWorld == true

    internal fun reset() {
        rootScenarioRef = null
        subWorldScenarioViews.clear()
        mountedScenarioView = null
    }

    internal fun installSingleWorld(normalized: Scenario) {
        rootScenarioRef = normalized
        subWorldScenarioViews.clear()
        subWorldScenarioViews[normalized.defaultWorldId] = normalized
        mountedScenarioView = normalized
        context.currentStepState.playableZoneMask = normalized.map.playableZoneMask
    }

    internal fun currentMountedScenarioView(): Scenario? {
        val mounted = mountedScenarioView ?: return null
        val state = context.currentStepState
        val wid = state.activeSubWorldId
        val desiredPlayers = state.dynamicRules.resolveEffectivePlayers(checkNotNull(rootScenarioRef).players)
        if (mounted.map.playableZoneMask === state.playableZoneMask &&
            mounted.map.tileDeltaRevision == state.tileDeltaTable.revision &&
            mounted.players == desiredPlayers
        ) {
            return mounted
        }
        return updateSubWorldTerrain(wid, state.tileDeltaTable, state.playableZoneMask)
    }

    internal fun syncViewsWithCurrentState() {
        val root = rootScenarioRef ?: return
        val state = context.currentStepState
        val desiredPlayers = state.dynamicRules.resolveEffectivePlayers(root.players)
        val swMap = state.subWorlds
        if (swMap == null) {
            val wid = root.defaultWorldId
            val current = subWorldScenarioViews[wid]
            if (current == null ||
                current.map.playableZoneMask !== state.playableZoneMask ||
                current.map.tileDeltaRevision != state.tileDeltaTable.revision ||
                current.players != desiredPlayers
            ) {
                updateSubWorldTerrain(wid, state.tileDeltaTable, state.playableZoneMask)
            } else {
                mountedScenarioView = current
            }
        } else {
            for ((wid, slot) in swMap) {
                val expectedMask = if (wid == state.activeSubWorldId) state.playableZoneMask else slot.state.playableZoneMask
                val expectedDeltas = if (wid == state.activeSubWorldId) state.tileDeltaTable else slot.state.tileDeltaTable
                val current = subWorldScenarioViews[wid]
                if (current == null ||
                    current.map.playableZoneMask !== expectedMask ||
                    current.map.tileDeltaRevision != expectedDeltas.revision ||
                    current.players != desiredPlayers
                ) {
                    updateSubWorldTerrain(wid, expectedDeltas, expectedMask)
                }
            }
            mountedScenarioView = subWorldScenarioViews[state.activeSubWorldId] ?: subWorldScenarioViews[root.defaultWorldId]
        }
    }

    internal fun scenarioViewFor(worldId: String): Scenario {
        val root = checkNotNull(rootScenarioRef) { "Simulation is closed" }
        val current = subWorldScenarioViews[worldId]
            ?: throw KnowledgeException("unknown-sub-world", "Sub-world '$worldId' is not declared")
        val state = context.currentStepState
        val stateMask = if (state.subWorlds != null) {
            if (worldId == state.activeSubWorldId) state.playableZoneMask else state.subWorlds?.get(worldId)?.state?.playableZoneMask
        } else {
            if (worldId == state.activeSubWorldId) state.playableZoneMask else null
        }
        val stateDeltas = if (state.subWorlds != null) {
            if (worldId == state.activeSubWorldId) state.tileDeltaTable else state.subWorlds?.get(worldId)?.state?.tileDeltaTable
        } else {
            if (worldId == state.activeSubWorldId) state.tileDeltaTable else null
        } ?: com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable.EMPTY
        val desiredPlayers = state.dynamicRules.resolveEffectivePlayers(root.players)
        if (stateMask !== current.map.playableZoneMask ||
            stateDeltas.revision != current.map.tileDeltaRevision ||
            current.players != desiredPlayers
        ) {
            return updateSubWorldTerrain(worldId, stateDeltas, stateMask)
        }
        return current
    }

    internal fun updateSubWorldPlayableZoneMask(
        worldId: String,
        nextMask: com.rustedwarfare.reforge.core.content.PlayableZoneMask?,
    ): Scenario {
        val state = context.currentStepState
        val deltas = if (state.subWorlds != null) {
            if (worldId == state.activeSubWorldId) state.tileDeltaTable
            else state.subWorlds?.get(worldId)?.state?.tileDeltaTable
                ?: com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable.EMPTY
        } else state.tileDeltaTable
        return updateSubWorldTerrain(worldId, deltas, nextMask)
    }

    internal fun updateSubWorldTerrain(
        worldId: String,
        tileDeltas: com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable,
        nextMask: com.rustedwarfare.reforge.core.content.PlayableZoneMask?,
    ): Scenario {
        val root = checkNotNull(rootScenarioRef) { "Simulation is closed" }
        val baseMap = root.mapForWorld(worldId)
        val deltaMap = if (!tileDeltas.isEmpty()) {
            baseMap.withTileDeltas(tileDeltas.deltas(), tileDeltas.revision)
        } else {
            baseMap
        }
        val derivedMap = deltaMap.withPlayableZoneMask(nextMask)
        val desiredPlayers = context.currentStepState.dynamicRules.resolveEffectivePlayers(root.players)
        val prevView = subWorldScenarioViews[worldId] ?: root
        val updatedView = if (prevView.map === derivedMap && prevView.players == desiredPlayers) {
            prevView
        } else {
            prevView.copy(map = derivedMap, players = desiredPlayers)
        }
        subWorldScenarioViews[worldId] = updatedView
        if (context.currentStepState.activeSubWorldId == worldId) {
            mountedScenarioView = updatedView
        }
        return updatedView
    }

    internal fun initializeMultiWorld(
        normalized: Scenario,
        world: WorldHandle,
        teamByPlayerId: Map<String, String>,
        strictHardHull: Boolean,
    ) {
        rootScenarioRef = normalized
        subWorldScenarioViews.clear()
        val spawnsByWorld = LinkedHashMap<String, MutableList<UnitSpawn>>(normalized.subWorlds.size * 2)
        for (sw in normalized.subWorlds) {
            spawnsByWorld[sw.worldId] = mutableListOf()
            val view = if (sw.map === normalized.map) normalized else normalized.copy(map = sw.map)
            subWorldScenarioViews[sw.worldId] = view
        }
        val spawnById = normalized.units.associateBy { it.unitId }
        for (spawn in normalized.units.sortedBy { it.unitId }) {
            val wid = spawn.worldId ?: normalized.defaultWorldId
            checkNotNull(spawnsByWorld[wid]).add(spawn)
        }
        val outer = context.currentStepState
        val slots = LinkedHashMap<String, SubWorldSlot>(normalized.subWorlds.size * 2)
        val needsMissileIndex = normalized.unitDefinitions.values.any {
            it.combat?.projectile?.missile != null || it.maintenance != null
        }
        for (sw in normalized.subWorlds) {
            val worldSpawns = checkNotNull(spawnsByWorld[sw.worldId])
            val swView = checkNotNull(subWorldScenarioViews[sw.worldId])
            val inner = StepState(
                activeSubWorldId = sw.worldId,
                flowFields = com.rustedwarfare.reforge.core.navigation.ChunkedFlowFieldAdapter(pagePool = outer.flowFields.pagePool),
            )
            inner.playableZoneMask = sw.map.playableZoneMask
            inner.spatialIndex.forceStrictHardHull = strictHardHull
            inner.spatialIndex.teamByPlayerId = teamByPlayerId
            inner.flowFields.flowCostModulator = context.flowCostModulator
            val swScenarioForBuildings = swView.copy(units = worldSpawns)
            inner.buildingTerrain = BuildingTerrain.initial(swScenarioForBuildings)
            val awake = !sw.wakeOnEnter || worldSpawns.isNotEmpty()
            val slot = SubWorldSlot(
                worldId = sw.worldId,
                map = sw.map,
                wakeOnEnter = sw.wakeOnEnter,
                awake = awake,
                steppedSteps = 0L,
                state = inner,
            )
            slots[sw.worldId] = slot
        }
        outer.subWorlds = slots
        for (sw in normalized.subWorlds) {
            val worldSpawns = checkNotNull(spawnsByWorld[sw.worldId])
            val swView = checkNotNull(subWorldScenarioViews[sw.worldId])
            val slot = checkNotNull(slots[sw.worldId])
            SubWorldStateMount.mountInto(outer, slot)
            mountedScenarioView = swView
            for (spawn in worldSpawns) {
                UnitRegistration.initial(outer, swView, spawn)
            }
            outer.units.values.toList().forEach { u ->
                UnitAttachments.initialize(outer, swView, u, spawnById[u.unitId]?.initialAttachmentOverrides.orEmpty())
            }
            outer.populateMap(swView)
            outer.missileTargets = if (needsMissileIndex) {
                MissileTargetIndex.initial(sw.map, outer.units.values)
            } else null
            SubWorldStateMount.syncFrom(outer, slot)
        }
        val defaultSlot = checkNotNull(slots[normalized.defaultWorldId])
        SubWorldStateMount.mountInto(outer, defaultSlot)
        mountedScenarioView = checkNotNull(subWorldScenarioViews[normalized.defaultWorldId])
    }

    internal fun initializeMultiWorldVisionAndBuildings(world: WorldHandle, rules: KnowledgeRules?) {
        val root = checkNotNull(rootScenarioRef)
        val slots = context.currentStepState.subWorlds ?: return
        for (sw in root.subWorlds) {
            val slot = checkNotNull(slots[sw.worldId])
            withMountedSubWorld(sw.worldId) {
                if (rules != null) {
                    val stores = linkedMapOf<String, PlayerTerrainKnowledge>()
                    var committed = false
                    try {
                        for (player in root.players) {
                            stores[player.playerId] = PlayerTerrainKnowledge.createWithStaticTerrain(
                                world,
                                player.playerId,
                                sw.map.widthTiles,
                                sw.map.heightTiles,
                                rules,
                                sw.map.blocking,
                                sw.map.groundGids,
                                sw.map.staticLayerBlockMasks,
                            )
                        }
                        context.knowledgeStores = stores
                        context.knowledgeRules = rules
                        committed = true
                    } finally {
                        if (!committed) stores.values.forEach { it.close() }
                    }
                    context.matchRules.commitAutomaticKnowledge(checkNotNull(context.matchRules.prepareAutomaticKnowledge()))
                }
                context.matchRules.prepareBuildings(context.automaticVisionSnapshots)?.let {
                    context.matchRules.commitBuildings(it)
                }
            }
            // Keep wake_on_enter empty worlds dormant after opening fog initialization.
            if (sw.wakeOnEnter && slot.state.units.isEmpty() && slot.state.projectiles.isEmpty()) {
                slot.awake = false
            }
        }
    }

    internal fun closeAllKnowledgeStores() {
        val slots = context.currentStepState.subWorlds
        if (slots != null) {
            SubWorldStateMount.syncMounted(context.currentStepState)
            for (slot in slots.values) {
                slot.state.knowledgeStores?.values?.forEach { it.close() }
            }
        } else {
            context.knowledgeStores?.values?.forEach { it.close() }
        }
    }

    internal fun mount(worldId: String): SubWorldSlot {
        val outer = context.currentStepState
        val slot = SubWorldStateMount.switchTo(outer, worldId)
        mountedScenarioView = scenarioViewFor(worldId)
        return slot
    }

    internal inline fun <T> withMountedSubWorld(worldId: String, block: () -> T): T {
        val outer = context.currentStepState
        if (outer.subWorlds == null) {
            val root = rootScenarioRef
            if (root != null && worldId != root.defaultWorldId) {
                throw KnowledgeException("unknown-sub-world", "Sub-world '$worldId' is not declared")
            }
            return block()
        }
        val previousId = outer.activeSubWorldId
        val previousView = mountedScenarioView
        mount(worldId)
        return try {
            block()
        } finally {
            SubWorldStateMount.syncMounted(outer)
            if (outer.subWorlds?.containsKey(previousId) == true) {
                SubWorldStateMount.switchTo(outer, previousId)
                mountedScenarioView = previousView ?: subWorldScenarioViews[previousId]
            }
        }
    }

    internal fun ensureSlotMutableAndMounted(worldId: String, wake: Boolean = true) {
        val outer = context.currentStepState
        val swMap = outer.subWorlds ?: return
        val slot = checkNotNull(swMap[worldId]) { "Unknown sub-world '$worldId'" }
        val rollback = context.activeCandidateRollback ?: PathSearchRollback()
        val wasShared = slot.sharedDormant
        slot.ensureMutable(rollback)
        if (wake) slot.awake = true
        slot.state.spatialIndex.forceStrictHardHull = context.kinematicsConfig.envelopeMode == EnvelopeMode.STRICT_HARD_HULL
        if (outer.activeSubWorldId == worldId) {
            if (wasShared) {
                SubWorldStateMount.mountInto(outer, slot)
            }
        } else {
            SubWorldStateMount.syncMounted(outer)
            SubWorldStateMount.mountInto(outer, slot)
        }
        mountedScenarioView = scenarioViewFor(worldId)
    }

    internal fun resolveActionWorldId(action: Action): String {
        val root = rootScenarioRef ?: return Scenario.DEFAULT_SUB_WORLD_ID
        val explicit = action.worldId
        if (explicit != null) return explicit
        if (!root.isMultiWorld) return root.defaultWorldId
        val state = context.currentStepState
        state.scheduledActionWorlds[action]?.let { return it }
        val actorUnitId = action.unitId.takeIf { it.isNotBlank() }
        if (actorUnitId != null) {
            SubWorldStateMount.findUnitWorldId(state, actorUnitId)?.let { return it }
        }
        if (action is ExpediteBlueprintAction) {
            action.builderUnitIds.firstNotNullOfOrNull { SubWorldStateMount.findUnitWorldId(state, it) }?.let { return it }
        }
        if (action is ReleaseRallyAction) {
            val swMap = state.subWorlds
            if (swMap != null) {
                SubWorldStateMount.syncMounted(state)
                for ((wid, slot) in swMap) {
                    if (slot.state.cohortMissions.summariesForPlayer(action.actorPlayerId).any { it.missionId == action.missionId }) {
                        return wid
                    }
                }
            }
        }
        if (action is PlaceBlueprintAction || action is CancelBlueprintAction ||
            action is RebuildDestroyedAction || action is EraseDestroyedRecordAction ||
            action is ExpediteBlueprintAction
        ) {
            if (context.aiSession.inAiBatchSubmission || state.activeSubWorldId != root.defaultWorldId) {
                return state.activeSubWorldId
            }
        }
        return root.defaultWorldId
    }

    internal fun isSubWorldAwake(worldId: String): Boolean {
        val root = checkNotNull(rootScenarioRef) { "Simulation is closed" }
        val slots = context.currentStepState.subWorlds
        if (slots == null) {
            require(worldId == root.defaultWorldId) { "Unknown sub-world '$worldId'" }
            return true
        }
        return requireNotNull(slots[worldId]) { "Unknown sub-world '$worldId'" }.awake
    }

    internal fun subWorldSteppedCount(worldId: String): Long {
        val root = checkNotNull(rootScenarioRef) { "Simulation is closed" }
        val slots = context.currentStepState.subWorlds
        if (slots == null) {
            require(worldId == root.defaultWorldId) { "Unknown sub-world '$worldId'" }
            return context.stepIndex
        }
        return requireNotNull(slots[worldId]) { "Unknown sub-world '$worldId'" }.steppedSteps
    }

    internal fun forEachSubWorld(block: () -> Unit) {
        val slots = context.currentStepState.subWorlds
        if (slots == null) {
            block()
            return
        }
        val root = checkNotNull(rootScenarioRef)
        for (sw in root.subWorlds) {
            val slot = slots[sw.worldId] ?: continue
            if (slot.frozen || slot.sharedDormant && slot.state.units.isEmpty()) continue
            withMountedSubWorld(sw.worldId, block)
        }
    }

    internal fun requestGroupMove(
        actor: String,
        unitIds: Collection<String>,
        click: Position,
        cohortEscort: Boolean,
    ): com.rustedwarfare.reforge.core.navigation.GroupMoveRequest? {
        if (!isMultiWorld) return context.commands.requestGroupMove(actor, unitIds, click, cohortEscort)
        val firstWid = unitIds.firstNotNullOfOrNull { SubWorldStateMount.findUnitWorldId(context.currentStepState, it) }
            ?: return null
        if (context.currentStepState.subWorlds?.get(firstWid)?.frozen == true) return null
        return withMountedSubWorld(firstWid) {
            context.commands.requestGroupMove(actor, unitIds, click, cohortEscort)
        }
    }

    internal fun requestFormationGroupMove(
        actor: String,
        slotsByUnit: Map<String, Position>,
        midpoint: Position,
        cohortEscort: Boolean,
    ): com.rustedwarfare.reforge.core.navigation.GroupMoveRequest? {
        if (!isMultiWorld) return context.commands.requestFormationGroupMove(actor, slotsByUnit, midpoint, cohortEscort)
        val firstWid = slotsByUnit.keys.firstNotNullOfOrNull { SubWorldStateMount.findUnitWorldId(context.currentStepState, it) }
            ?: return null
        if (context.currentStepState.subWorlds?.get(firstWid)?.frozen == true) return null
        return withMountedSubWorld(firstWid) {
            context.commands.requestFormationGroupMove(actor, slotsByUnit, midpoint, cohortEscort)
        }
    }

    internal fun submitAction(action: Action, plan: com.rustedwarfare.reforge.core.navigation.GroupMoveRequest?): com.rustedwarfare.reforge.core.sim.ActionResult {
        val root = rootScenarioRef
        val explicit = action.worldId
        if (explicit != null && root != null && root.subWorld(explicit) == null) {
            return com.rustedwarfare.reforge.core.sim.ActionResult.Rejected(
                action.actionId,
                com.rustedwarfare.reforge.core.sim.SimulationError("unknown-sub-world", "Sub-world '$explicit' is not declared"),
            )
        }
        if (!isMultiWorld) return context.commands.submit(action, plan)
        val targetWid = resolveActionWorldId(action)
        if (root != null && root.subWorld(targetWid) == null) {
            return com.rustedwarfare.reforge.core.sim.ActionResult.Rejected(
                action.actionId,
                com.rustedwarfare.reforge.core.sim.SimulationError("unknown-sub-world", "Sub-world '$targetWid' is not declared"),
            )
        }
        if (context.currentStepState.subWorlds?.get(targetWid)?.frozen == true) {
            return com.rustedwarfare.reforge.core.sim.ActionResult.Rejected(
                action.actionId,
                com.rustedwarfare.reforge.core.sim.SimulationError("inactive-sub-world", "Sub-world is not active"),
            )
        }
        return withMountedSubWorld(targetWid) {
            val result = context.commands.submit(action, plan)
            if (result is com.rustedwarfare.reforge.core.sim.ActionResult.Accepted && result.queuedForStep != null) {
                context.currentStepState.scheduledActionWorlds[action] = targetWid
            }
            result
        }
    }

    internal fun registerRegionTransferLink(world: WorldHandle, link: com.rustedwarfare.reforge.core.sim.RegionTransferLink) {
        context.checkKnowledgeWorld(world)
        SubWorldStateMount.validateRegionLink(checkNotNull(rootScenarioRef), link)
        val links = context.currentStepState.regionTransferLinks
        links.removeAll { it.linkId == link.linkId }
        links.add(link)
    }

    internal fun updateSpatialForceStrict(envelopeMode: EnvelopeMode) {
        val strict = envelopeMode == EnvelopeMode.STRICT_HARD_HULL
        val slots = context.currentStepState.subWorlds
        if (slots == null) {
            context.spatialIndex.forceStrictHardHull = strict
        } else {
            for (slot in slots.values) {
                if (!slot.sharedDormant) {
                    slot.state.spatialIndex.forceStrictHardHull = strict
                }
            }
        }
    }
}

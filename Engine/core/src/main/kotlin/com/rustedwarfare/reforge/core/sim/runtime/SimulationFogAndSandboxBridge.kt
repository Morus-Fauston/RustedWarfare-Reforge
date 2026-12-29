package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.FlowCostModulator
import com.rustedwarfare.reforge.core.navigation.LocalAvoidancePolicy
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.navigation.movementBlocked
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Fog-of-war terrain knowledge lifecycle, fog-reveal blueprint/wreck invalidation, and forked
 * forward-search state installation bridge extracted from [SimulationContext].
 */
internal class SimulationFogAndSandboxBridge(private val context: SimulationContext) {
    internal fun enableKnowledge(world: WorldHandle, rules: KnowledgeRules) {
        context.checkKnowledgeWorld(world)
        if (context.knowledgeStores != null) {
            throw KnowledgeException("already-enabled", "Knowledge is already enabled for this world")
        }
        val currentScenario = checkNotNull(context.currentScenario)
        val pending = linkedMapOf<String, PlayerTerrainKnowledge>()
        var committed = false
        try {
            for (player in currentScenario.players) {
                pending[player.playerId] = PlayerTerrainKnowledge.createWithStaticTerrain(
                    world,
                    player.playerId,
                    currentScenario.map.widthTiles,
                    currentScenario.map.heightTiles,
                    rules,
                    currentScenario.map.blocking,
                    currentScenario.map.groundGids,
                    currentScenario.map.staticLayerBlockMasks,
                )
            }
            context.knowledgeStores = pending
            context.knowledgeRules = rules
            committed = true
        } finally {
            if (!committed) pending.values.forEach { it.close() }
        }
    }

    internal fun acceptVisibleTerrain(world: WorldHandle, playerId: String, visibleTerrain: List<VisibleTerrainCell>) {
        context.checkKnowledgeWorld(world)
        requireVisibleStage(playerId)
        val stores = context.knowledgeStores ?: throw KnowledgeException("not-enabled", "Knowledge is not enabled")
        val store = stores[playerId] ?: throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        if (context.automaticVisionSnapshots != null) {
            throw KnowledgeException("automatic-vision", "Automatic vision owns terrain projection")
        }
        if (context.knowledgeRules?.pathSource != PathInformationSource.PLAYER_KNOWLEDGE) {
            store.accept(world, visibleTerrain)
            recheckPlayerBlueprintsAndWrecks(
                state = context.currentStepState,
                input = checkNotNull(context.currentScenario),
                playerId = playerId,
                knowledge = store.snapshot(world),
                authorizedBuildings = context.buildingKnowledge[playerId],
                emitInvalidateObservation = true,
            )
            return
        }
        val before = store.snapshot(world)
        store.accept(world, visibleTerrain)
        val after = store.snapshot(world)
        val input = checkNotNull(context.currentScenario)
        val groundTypes = input.unitDefinitions.values.flatMap(UnitLocomotion::routeTypes)
            .filter { it != MovementType.LAND && it != MovementType.AIR }.distinct()
        for (row in 0 until after.height) {
            for (column in 0 until after.width) {
                if ((!before.planningBlocked(column, row) && after.planningBlocked(column, row)) ||
                    groundTypes.any { type ->
                        !before.movementBlocked(column, row, type, input.map.tileSets) &&
                            after.movementBlocked(column, row, type, input.map.tileSets)
                    }
                ) {
                    context.pendingKnowledgeDiscoveries.getOrPut(playerId) { linkedMapOf() }[column to row] = after.revision
                }
            }
        }
        recheckPlayerBlueprintsAndWrecks(
            state = context.currentStepState,
            input = input,
            playerId = playerId,
            knowledge = after,
            authorizedBuildings = context.buildingKnowledge[playerId],
            emitInvalidateObservation = true,
        )
    }

    private fun requireVisibleStage(playerId: String) {
        val root = checkNotNull(context.rootScenario)
        val state = context.currentStepState
        if (root.isMultiWorld && state.activeSubWorldId !in state.accessFor(root, playerId).labels) {
            throw KnowledgeException("unauthorized-sub-world", "Sub-world unavailable to player")
        }
    }

    internal fun knowledgeSnapshot(world: WorldHandle, playerId: String): KnowledgeSnapshot {
        context.checkKnowledgeWorld(world)
        requireVisibleStage(playerId)
        val stores = context.knowledgeStores ?: throw KnowledgeException("not-enabled", "Knowledge is not enabled")
        val store = stores[playerId] ?: throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        return store.snapshot(world)
    }

    internal fun knowledgeSnapshot(world: WorldHandle, playerId: String, subWorldId: String): KnowledgeSnapshot {
        context.checkKnowledgeWorld(world)
        return context.subWorldCoordinator.withMountedSubWorld(subWorldId) {
            knowledgeSnapshot(world, playerId)
        }
    }

    internal fun visionSnapshot(world: WorldHandle, playerId: String): VisionSnapshot {
        context.checkKnowledgeWorld(world)
        requireVisibleStage(playerId)
        val snapshots = context.automaticVisionSnapshots ?: throw KnowledgeException("not-enabled", "Automatic vision is not enabled")
        return snapshots[playerId] ?: throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
    }

    internal fun visionSnapshot(world: WorldHandle, playerId: String, subWorldId: String): VisionSnapshot {
        context.checkKnowledgeWorld(world)
        return context.subWorldCoordinator.withMountedSubWorld(subWorldId) {
            visionSnapshot(world, playerId)
        }
    }

    internal fun clearBuilderBlueprintTasks(
        stepState: StepState,
        ownerPlayerId: String,
        removedBlueprintIds: Set<String>,
    ) {
        if (removedBlueprintIds.isEmpty()) return
        for (unit in stepState.units.values) {
            if (!unit.alive || unit.ownerPlayerId != ownerPlayerId || unit.tasks.isEmpty()) continue
            val tasks = unit.tasks
            var matched = false
            for (i in 0 until tasks.size) {
                if (tasks[i].blueprintId in removedBlueprintIds) {
                    matched = true
                    break
                }
            }
            if (!matched) continue
            val headRemoved = tasks[0].blueprintId in removedBlueprintIds
            var rebuilt = UnitTaskQueue()
            for (i in 0 until tasks.size) {
                val task = tasks[i]
                if (task.blueprintId !in removedBlueprintIds) {
                    rebuilt = rebuilt.append(task)
                }
            }
            unit.taskQueue = rebuilt
            if (headRemoved) {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                unit.cancelRoute(clearRequested = true)
                unit.constructionElapsed = 0f
                unit.constructionWorking = false
                unit.resetTouchdownYieldWait()
            }
        }
    }

    internal fun invalidateBlueprintsAndWrecksOnFogReveal(
        candidate: CandidateStep,
        stagedKnowledge: AutomaticKnowledgeCommit?,
        stagedBuildings: BuildingCommit?,
        input: Scenario,
    ) {
        val state = candidate.state
        if (state.blueprintPool.isEmpty() && state.destroyedBuildingLog.isEmpty()) return
        val knowledgeChanged = stagedKnowledge?.changedKnowledgePlayers.orEmpty()
        val buildingsChanged = stagedBuildings?.changedBuildingPlayers.orEmpty()
        if (knowledgeChanged.isEmpty() && buildingsChanged.isEmpty()) return

        val affectedPlayers: Collection<String> = when {
            knowledgeChanged.isEmpty() -> buildingsChanged
            buildingsChanged.isEmpty() -> knowledgeChanged
            else -> LinkedHashSet<String>(knowledgeChanged.size + buildingsChanged.size).also {
                it.addAll(knowledgeChanged)
                it.addAll(buildingsChanged)
            }
        }
        val activeWorldHandle = checkNotNull(context.activeWorldOrNull)
        for (playerId in affectedPlayers) {
            val hasBp = state.blueprintPool.hasOwner(playerId)
            val hasWrecks = state.destroyedBuildingLog.hasOwner(playerId)
            if (!hasBp && !hasWrecks) continue
            val latestKnowledge = stagedKnowledge?.stores?.get(playerId)?.snapshot(activeWorldHandle)
                ?: state.knowledgeStores?.get(playerId)?.snapshot(activeWorldHandle)
            val latestBuildings = stagedBuildings?.owners?.get(playerId) ?: state.buildingKnowledge[playerId]
            recheckPlayerBlueprintsAndWrecks(
                state = state,
                input = input,
                playerId = playerId,
                knowledge = latestKnowledge,
                authorizedBuildings = latestBuildings,
                emitInvalidateObservation = false,
            )
        }
    }

    internal fun recheckPlayerBlueprintsAndWrecks(
        state: StepState,
        input: Scenario,
        playerId: String,
        knowledge: KnowledgeSnapshot?,
        authorizedBuildings: BuildingKnowledge?,
        emitInvalidateObservation: Boolean,
    ) {
        var anyMutated = false
        if (state.blueprintPool.hasOwner(playerId)) {
            val blueprints = state.blueprintPool.forOwner(playerId)
            var invalidIds: MutableSet<String>? = null
            for (i in 0 until blueprints.size) {
                val bp = blueprints[i]
                val desiredDef = input.unitDefinitions[bp.desiredTypeId]
                val rootDef = input.unitDefinitions[bp.rootTypeId]
                val invalid = desiredDef == null ||
                    ConstructionBlueprintPool.isKnownPlacementInvalid(
                        input.map,
                        bp.position,
                        desiredDef,
                        knowledge,
                        authorizedBuildings,
                    ) ||
                    (rootDef != null && rootDef !== desiredDef &&
                        ConstructionBlueprintPool.isKnownPlacementInvalid(
                            input.map,
                            bp.position,
                            rootDef,
                            knowledge,
                            authorizedBuildings,
                        ))
                if (invalid) {
                    val set = invalidIds ?: LinkedHashSet<String>(4).also { invalidIds = it }
                    set.add(bp.blueprintId)
                }
            }
            val toRemove = invalidIds
            if (toRemove != null && toRemove.isNotEmpty()) {
                if (emitInvalidateObservation) {
                    context.materializeRetainedSnapshotsBeforeInPlaceMutation()
                }
                val (nextPool, removed) = state.blueprintPool.removeByIds(playerId, toRemove)
                state.blueprintPool = nextPool
                clearBuilderBlueprintTasks(state, playerId, toRemove)
                for (i in 0 until removed.size) {
                    state.pendingEvents += Event("blueprint-invalidated-fog", removed[i].blueprintId)
                }
                anyMutated = true
            }
        }
        if (state.destroyedBuildingLog.hasOwner(playerId)) {
            val wrecks = state.destroyedBuildingLog.forOwner(playerId)
            var invalidWrecks: MutableSet<String>? = null
            for (i in 0 until wrecks.size) {
                val wreck = wrecks[i]
                val def = input.unitDefinitions[wreck.typeId]
                val invalid = def == null ||
                    ConstructionBlueprintPool.isKnownPlacementInvalid(
                        input.map,
                        wreck.position,
                        def,
                        knowledge,
                        authorizedBuildings,
                    )
                if (invalid) {
                    val set = invalidWrecks ?: LinkedHashSet<String>(4).also { invalidWrecks = it }
                    set.add(wreck.recordId)
                }
            }
            val toRemove = invalidWrecks
            if (toRemove != null && toRemove.isNotEmpty()) {
                if (emitInvalidateObservation && !anyMutated) {
                    context.materializeRetainedSnapshotsBeforeInPlaceMutation()
                }
                val (nextLog, _) = state.destroyedBuildingLog.removeByIds(playerId, toRemove)
                state.destroyedBuildingLog = nextLog
                anyMutated = true
            }
        }
        if (emitInvalidateObservation && anyMutated) {
            context.invalidateObservation()
        }
    }

    internal fun installForkedSearchState(
        forkedScenario: Scenario,
        forkedWorldHandle: WorldHandle,
        forkedState: StepState,
        forkedKnowledgeRules: KnowledgeRules?,
        inheritedTrafficSeparation: Boolean,
        inheritedLocalAvoidancePolicy: LocalAvoidancePolicy?,
        inheritedFlowCostModulator: FlowCostModulator?,
    ) {
        context.installForkedLifecycleFields(
            forkedScenario = forkedScenario,
            forkedWorldHandle = forkedWorldHandle,
            forkedState = forkedState,
            forkedKnowledgeRules = forkedKnowledgeRules,
            inheritedTrafficSeparation = inheritedTrafficSeparation,
            inheritedLocalAvoidancePolicy = inheritedLocalAvoidancePolicy,
            inheritedFlowCostModulator = inheritedFlowCostModulator,
        )
        if (forkedScenario.automaticVision != null && forkedState.knowledgeStores != null) {
            context.matchRules.prepareAutomaticKnowledge()?.let { context.matchRules.commitAutomaticKnowledge(it) }
        }
        context.matchRules.prepareBuildings(context.automaticVisionSnapshots)?.let { context.matchRules.commitBuildings(it) }
        context.aiSession.registerDefaultControllers(forkedWorldHandle, forkedScenario)
    }
}

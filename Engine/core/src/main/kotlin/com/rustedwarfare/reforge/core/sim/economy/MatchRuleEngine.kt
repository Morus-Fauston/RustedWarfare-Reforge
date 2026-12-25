package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.navigation.PathSearchReason
import com.rustedwarfare.reforge.core.navigation.TacticalRouteResolution
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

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
    fun copyFrom(source: MutablePlayerMatchStats) {
        status = source.status
        eliminationReason = source.eliminationReason
        eliminatedAtStep = source.eliminatedAtStep
        unitsProduced = source.unitsProduced
        buildingsConstructed = source.buildingsConstructed
        unitsKilled = source.unitsKilled
        unitsLost = source.unitsLost
        totalIncomeCredits = source.totalIncomeCredits
    }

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
    fun fork(recycle: MatchRuntimeState? = null): MatchRuntimeState {
        val dst = recycle?.takeIf {
            it.publishMatchOutcome == publishMatchOutcome && it.winMode == winMode &&
                it.incomeMultiplier.toRawBits() == incomeMultiplier.toRawBits() &&
                it.initialDistinctTeamCount == initialDistinctTeamCount
        } ?: MatchRuntimeState(publishMatchOutcome, winMode, incomeMultiplier, initialDistinctTeamCount, LinkedHashMap())
        if (!dst.participants.keys.sameOrder(participants.keys)) dst.participants.clear()
        for ((id, src) in participants) {
            val stats = dst.participants[id]
            if (stats != null && stats.playerId == src.playerId && stats.teamId == src.teamId &&
                stats.normalizedTeamKey == src.normalizedTeamKey
            ) stats.copyFrom(src) else dst.participants[id] = src.copy()
        }
        dst.outcomeKind = outcomeKind
        dst.winningTeamId = winningTeamId
        dst.winningPlayerIds = winningPlayerIds
        dst.finishedAtStep = finishedAtStep
        dst.finishedAtTime = finishedAtTime
        return dst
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
    private val visionCommitter = FogVisionAndBuildingKnowledgeCommitter(stepRuntime)
    private var buildingTerrainSyncedStep: Long = Long.MIN_VALUE
    private var buildingTerrainSyncedState: StepState? = null
    private var buildingTerrainSyncedEvents: Int = -1
    private var buildingTerrainSyncedUnitCount: Int = -1
    private var buildingTerrainSyncedRef: BuildingTerrain? = null
    private val survivors = StepMarks()
    private var participants = arrayOfNulls<MutablePlayerMatchStats>(0)
    private val newlyEliminatedScratch = ArrayList<Pair<MutablePlayerMatchStats, MatchEliminationReason>>(4)
    internal val buildingSeatRebuildsCountForTest: Long
        get() = visionCommitter.buildingSeatRebuildsCountForTest

    fun resetCaches() {
        visionCommitter.resetCaches()
        buildingTerrainSyncedStep = Long.MIN_VALUE
        buildingTerrainSyncedState = null
        buildingTerrainSyncedEvents = -1
        buildingTerrainSyncedUnitCount = -1
        buildingTerrainSyncedRef = null
    }

    fun updateBuildingCachesAfterCommit(committed: BuildingCommit?) =
        visionCommitter.updateBuildingCachesAfterCommit(committed)

    fun prepareBuildings(views: Map<String, VisionSnapshot>?): BuildingCommit? =
        visionCommitter.prepareBuildings(views)

    fun commitBuildings(next: BuildingCommit) = visionCommitter.commitBuildings(next)

    fun prepareAutomaticKnowledge(): AutomaticKnowledgeCommit? = visionCommitter.prepareAutomaticKnowledge()

    fun commitAutomaticKnowledge(next: AutomaticKnowledgeCommit) = visionCommitter.commitAutomaticKnowledge(next)

    fun visionFor(playerId: String): VisionSnapshot? = visionCommitter.visionFor(playerId)

    fun isVisibleTo(playerId: String, storedPosition: Position, nativeTransportPlacement: Boolean = false): Boolean =
        visionCommitter.isVisibleTo(playerId, storedPosition, nativeTransportPlacement)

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
                BuildingTerrain.fromLive(
                    input.map,
                    PlayableZoneRuntime.activeUnitsForBuildingTerrain(input.map, st.units),
                    prev,
                ).also {
                    st.buildingTerrain = it
                    buildingTerrainSyncedStep = step.stepIndex
                    buildingTerrainSyncedState = st
                    buildingTerrainSyncedEvents = st.pendingEvents.size
                    buildingTerrainSyncedUnitCount = st.units.size
                    buildingTerrainSyncedRef = it
                }
            }
        }
        val task = worker.headTask
        if (task?.automaticRepair != true && task?.kind != UnitTaskKind.BUILD &&
            task?.kind != UnitTaskKind.CONSTRUCT && task?.kind != UnitTaskKind.RECLAIM
        ) {
            checkNotNull(st.productionLedger)
            worker.constructionWorking = false
            BuildingWork.finishActivity(worker, st.units, step.delta)
            return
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
            stepRuntime.currentStepState.slots.release(removed)
            stepRuntime.currentStepState.scriptSidecar.removeUnit(id)
            val cargoIds = removed.transportState?.passengerIds
            Transport.onRemoved(removed, stepRuntime.currentStepState.units, input.map)
            stepRuntime.currentStepState.spatialIndex.remove(id)
            if (cargoIds != null) {
                for (cid in cargoIds) stepRuntime.currentStepState.units[cid]?.let(stepRuntime.currentStepState.spatialIndex::relocate)
            }
            stepRuntime.currentStepState.missileTargets = stepRuntime.currentStepState.missileTargets?.remove(id)
            stepRuntime.currentStepState.buildingTerrain = BuildingTerrain.fromLive(
                input.map,
                PlayableZoneRuntime.activeUnitsForBuildingTerrain(input.map, stepRuntime.currentStepState.units),
                checkNotNull(stepRuntime.currentStepState.buildingTerrain),
            )
        }
        change.created?.let { created ->
            finalizeConstructedUnit(created, worker, buildHeadBlueprintId, input)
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

    private fun finalizeConstructedUnit(
        created: MutableUnit,
        worker: MutableUnit,
        buildHeadBlueprintId: String?,
        input: Scenario,
    ) {
        if (created.definition.building != null) {
            reconcileBlueprintsAfterBuildingTouchdown(created, worker, buildHeadBlueprintId, input)
        }
        if (BuildingWork.isReady(created)) {
            if (created.definition.building != null) recordBuildingConstructed(created.ownerPlayerId)
            else recordUnitProduced(created.ownerPlayerId)
            advanceAutoUpgradeChain(created)
        }
    }

    private fun reconcileBlueprintsAfterBuildingTouchdown(
        created: MutableUnit,
        worker: MutableUnit,
        buildHeadBlueprintId: String?,
        input: Scenario,
    ) {
        val state = stepRuntime.currentStepState
        state.buildingTerrain?.let { prev ->
            state.buildingTerrain = BuildingTerrain.fromLive(
                input.map,
                PlayableZoneRuntime.activeUnitsForBuildingTerrain(input.map, state.units),
                prev,
            )
        }
        val createdCells = ConstructionBlueprintPool.footprintCells(input.map, created.position, created.definition).toSet()
        if (state.destroyedBuildingLog.hasOwner(created.ownerPlayerId)) {
            state.destroyedBuildingLog = state.destroyedBuildingLog.removeOverlappingCells(
                created.ownerPlayerId,
                createdCells,
                input.map,
                input.unitDefinitions,
            )
        }
        if (!state.blueprintPool.hasOwner(created.ownerPlayerId)) return

        if (buildHeadBlueprintId != null) {
            val sourceBp = state.blueprintPool.get(buildHeadBlueprintId)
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
        for (bp in state.blueprintPool.forOwner(created.ownerPlayerId)) {
            if (bp.blueprintId in toRemove) continue
            val bpDef = input.unitDefinitions[bp.desiredTypeId] ?: input.unitDefinitions[bp.rootTypeId] ?: continue
            val bpRootDef = input.unitDefinitions[bp.rootTypeId]
            val bpCells = ConstructionBlueprintPool.blueprintFootprintCells(input.map, bp.position, bpDef, bpRootDef)
            if (bpCells.any { it in createdCells }) {
                toRemove.add(bp.blueprintId)
            }
        }
        if (toRemove.isEmpty()) return

        val (nextPool, _) = state.blueprintPool.removeByIds(created.ownerPlayerId, toRemove)
        state.blueprintPool = nextPool
        for (other in state.units.values) {
            if (!other.alive || other.ownerPlayerId != created.ownerPlayerId || other.tasks.isEmpty()) continue
            reconcileBuilderTasksForTouchdown(other, worker, created, buildHeadBlueprintId, toRemove, state)
        }
    }

    private fun reconcileBuilderTasksForTouchdown(
        other: MutableUnit,
        worker: MutableUnit,
        created: MutableUnit,
        buildHeadBlueprintId: String?,
        toRemove: Set<String>,
        state: StepState,
    ) {
        val tasks = other.tasks
        if (tasks.none { it.blueprintId in toRemove }) return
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
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isSystemNeutral(unit.ownerPlayerId)) return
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
        val ledger = checkNotNull(stepRuntime.currentStepState.productionLedger)
        if (!ledger.upgradeAtHead(unit.unitId)) return
        val defBefore = unit.definition
        val events = applyUpgradeChange(upgrades.advance(unit, ledger))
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
        require(production.speedMultiplier.isFinite() && production.speedMultiplier > 0f)
        if (ledger.queues[factory.unitId]?.firstOrNull() !is PendingProduction) return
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
        val players = input.players
        survivors.begin(players.size)
        if (participants.size < players.size) participants = arrayOfNulls(players.size)
        var activeParticipantCount = 0
        for (i in players.indices) {
            val stats = runtime.participants[players[i].playerId]
            participants[i] = stats
            if (stats?.status == MatchPlayerStatus.ACTIVE) activeParticipantCount++
        }
        var remaining = activeParticipantCount
        val newlyEliminated = newlyEliminatedScratch
        newlyEliminated.clear()
        try {
            if (activeParticipantCount > 0) {
                val swMap = stepRuntime.currentStepState.subWorlds
                if (swMap == null) {
                    scanSurvivorsInState(stepRuntime.currentStepState, input, runtime, remaining)
                } else {
                    SubWorldStateMount.syncMounted(stepRuntime.currentStepState)
                    for (slot in swMap.values) {
                        remaining = scanSurvivorsInState(slot.state, input, runtime, remaining)
                        if (remaining == 0) break
                    }
                }
            }
            var firstTeam: String? = null
            var multipleTeams = false
            for (i in players.indices) {
                val stats = participants[i] ?: continue
                if (stats.status != MatchPlayerStatus.ACTIVE) continue
                if (firstTeam == null) firstTeam = stats.normalizedTeamKey
                else if (stats.normalizedTeamKey != firstTeam) multipleTeams = true
                if (i !in survivors) {
                    val reason = if (runtime.winMode == MatchWinMode.STANDARD) {
                        MatchEliminationReason.LOST_SURVIVAL_PIVOT
                    } else {
                        MatchEliminationReason.ELIMINATED_ALL_UNITS
                    }
                    newlyEliminated += stats to reason
                }
            }
            if (newlyEliminated.isEmpty() && (runtime.initialDistinctTeamCount < 2 || multipleTeams)) return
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
            participants.fill(null, 0, players.size)
            newlyEliminated.clear()
        }
    }

    private fun scanSurvivorsInState(
        scanState: StepState,
        input: Scenario,
        runtime: MatchRuntimeState,
        initialRemaining: Int,
    ): Int {
        var remaining = initialRemaining
        val slots = scanState.slots
        for (cell in 0 until slots.limit) {
            val unit = slots[cell] ?: continue
            if (!unit.alive || unit.reclaimed || unit.attachment != null) continue
            val i = slots.playerIndex(cell)
            if (i < 0 || i in survivors || participants[i]?.status != MatchPlayerStatus.ACTIVE) continue
            if (unitQualifiesAsSurvivor(scanState, input, runtime.winMode, unit)) {
                survivors.add(i)
                if (--remaining == 0) return 0
            }
        }
        return remaining
    }

    private fun unitQualifiesAsSurvivor(
        scanState: StepState,
        input: Scenario,
        winMode: MatchWinMode,
        unit: MutableUnit,
    ): Boolean = when (winMode) {
        MatchWinMode.STANDARD -> {
            if (!BuildingWork.isReady(unit) || !isStandardSurvivalDefinition(unit.definition)) {
                false
            } else {
                val carrierId = unit.carriedBy
                carrierId == null || scanState.units[carrierId]?.let {
                    it.alive && !it.reclaimed && areAllies(input, unit.ownerPlayerId, it.ownerPlayerId)
                } == true
            }
        }
        MatchWinMode.ELIMINATION -> {
            val carrierId = unit.carriedBy
            carrierId == null || scanState.units[carrierId]?.let { it.alive && !it.reclaimed } == true
        }
        MatchWinMode.SANDBOX -> true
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
        for (act in removedScheduled) {
            stepRuntime.currentStepState.scheduledActionGroups.remove(act)
            stepRuntime.currentStepState.scheduledActionBatchTokens.remove(act)
        }
        stepRuntime.currentStepState.scheduledActions.removeAll { it.actorPlayerId == playerId }
        val prevSuppress = suppressStatsDuringEliminationSweep
        suppressStatsDuringEliminationSweep = true
        try {
            stepRuntime.forEachSubWorld {
                val input = checkNotNull(stepRuntime.currentScenario)
                stepRuntime.currentStepState.blueprintPool = stepRuntime.currentStepState.blueprintPool.removeOwner(playerId)
                stepRuntime.currentStepState.destroyedBuildingLog = stepRuntime.currentStepState.destroyedBuildingLog.removeOwner(playerId)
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
            }
        } finally {
            suppressStatsDuringEliminationSweep = prevSuppress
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
            !com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(player.playerId) &&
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

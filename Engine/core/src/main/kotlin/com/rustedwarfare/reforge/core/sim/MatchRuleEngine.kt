package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.AutomaticVision
import com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.knowledge.VisionSource
import com.rustedwarfare.reforge.core.knowledge.VisibleTerrainCell
import com.rustedwarfare.reforge.core.navigation.PathSearchReason
import com.rustedwarfare.reforge.core.navigation.TacticalRouteResolution
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.navigation.movementBlocked
import java.util.Collections

internal data class CombatLossSample(
    val stepIndex: Long,
    val simTime: Double,
    val victimPlayerId: String,
    val killerPlayerId: String?,
    val assetValue: Double,
)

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
    val recentLosses: ArrayDeque<CombatLossSample> = ArrayDeque(),
    var lastCombatLossTime: Double = 0.0,
    var cachedTelemetry: MacroTelemetrySnapshot? = null,
    var cachedTelemetryStep: Long = Long.MIN_VALUE,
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
            recentLosses = ArrayDeque(recentLosses),
            lastCombatLossTime = lastCombatLossTime,
            cachedTelemetry = cachedTelemetry,
            cachedTelemetryStep = cachedTelemetryStep,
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
internal class MatchRuleEngine(private val context: SimulationContext) {
    private var cachedBuildingTruthForMasks: BuildingTerrain? = null
    private var cachedBuildingKnowledgeMap: Map<String, BuildingKnowledge>? = null
    private var cachedBuildingVisibilityMasks: LongArray? = null

    fun resetCaches() {
        cachedBuildingTruthForMasks = null
        cachedBuildingKnowledgeMap = null
        cachedBuildingVisibilityMasks = null
    }

    fun updateBuildingCachesAfterCommit(committed: BuildingCommit?) {
        committed ?: return
        if (committed.visibilityMasks != null) {
            cachedBuildingTruthForMasks = committed.truth
            cachedBuildingKnowledgeMap = committed.owners
            cachedBuildingVisibilityMasks = committed.visibilityMasks
        } else if (committed.truth !== cachedBuildingTruthForMasks || committed.owners !== cachedBuildingKnowledgeMap) {
            resetCaches()
        }
    }

    fun prepareBuildings(views: Map<String, VisionSnapshot>?): BuildingCommit? {
        val old = context.buildingTerrain ?: return null
        val input = checkNotNull(context.currentScenario)
        val truth = BuildingTerrain.fromLive(input.map, context.units.values, old)
        val liveEntries = truth.liveEntries
        if (truth === old && liveEntries.isEmpty() && context.buildingKnowledge.size == input.players.size) {
            var allEmpty = true
            for (player in input.players) {
                val prev = context.buildingKnowledge[player.playerId]
                if (prev == null || prev.cells.isNotEmpty()) {
                    allEmpty = false
                    break
                }
            }
            if (allEmpty) {
                return BuildingCommit(truth, context.buildingKnowledge, emptyMap())
            }
        }
        val playerCount = input.players.size
        if (truth === old && context.buildingKnowledge.size == playerCount) {
            if (views == null && cachedBuildingTruthForMasks === truth && cachedBuildingKnowledgeMap === context.buildingKnowledge) {
                return BuildingCommit(truth, context.buildingKnowledge, emptyMap())
            }
            if (liveEntries.size <= 64 && cachedBuildingTruthForMasks === truth &&
                cachedBuildingKnowledgeMap === context.buildingKnowledge &&
                cachedBuildingVisibilityMasks?.size == playerCount
            ) {
                val prevMasks = checkNotNull(cachedBuildingVisibilityMasks)
                var allMatched = true
                for (pi in 0 until playerCount) {
                    val view = views?.getValue(input.players[pi].playerId)
                    var curMask = 0L
                    for (i in liveEntries.indices) {
                        val entry = liveEntries[i]
                        if (view == null || view.contains(entry.anchorCol, entry.anchorRow)) {
                            curMask = curMask or (1L shl i)
                        }
                    }
                    if (curMask != prevMasks[pi]) {
                        allMatched = false
                        break
                    }
                }
                if (allMatched) {
                    return BuildingCommit(truth, context.buildingKnowledge, emptyMap())
                }
            }
        }
        val owners = linkedMapOf<String, BuildingKnowledge>()
        val discoveries = linkedMapOf<String, Map<Pair<Int, Int>, Long>>()
        val nextMasks = if (liveEntries.size <= 64) LongArray(playerCount) else null
        for (pi in 0 until playerCount) {
            val player = input.players[pi]
            val view = views?.getValue(player.playerId)
            val authorized = LinkedHashSet<Pair<Int, Int>>(liveEntries.size * 9 + 4)
            var mask = 0L
            for (i in liveEntries.indices) {
                val entry = liveEntries[i]
                if (view == null || view.contains(entry.anchorCol, entry.anchorRow)) {
                    authorized.addAll(entry.footprint)
                    if (nextMasks != null) mask = mask or (1L shl i)
                }
            }
            if (nextMasks != null) nextMasks[pi] = mask
            val previous = context.buildingKnowledge[player.playerId]
            val next = BuildingKnowledge.projected(previous, authorized)
            owners[player.playerId] = next
            if (next !== previous) {
                val prevCells = previous?.cells ?: emptySet()
                val added = next.cells - prevCells
                if (added.isNotEmpty()) {
                    discoveries[player.playerId] = Collections.unmodifiableMap(added.associateWith { next.revision })
                }
            }
        }
        val frozenOwners = Collections.unmodifiableMap(owners)
        return BuildingCommit(truth, frozenOwners, Collections.unmodifiableMap(discoveries), nextMasks)
    }

    fun commitBuildings(next: BuildingCommit) {
        context.buildingTerrain = next.truth
        context.buildingKnowledge = next.owners
        context.pendingBuildingDiscoveries = next.discoveries
        updateBuildingCachesAfterCommit(next)
    }

    fun prepareAutomaticKnowledge(): AutomaticKnowledgeCommit? {
        val input = checkNotNull(context.currentScenario)
        if (input.automaticVision == null) return null
        val rules = checkNotNull(context.knowledgeRules)
        val oldStores = checkNotNull(context.knowledgeStores)
        val prevSnapshots = context.automaticVisionSnapshots
        val state = context.currentStepState
        val prevVisionState = state.automaticVisionState
        val sources = ArrayList<VisionSource>(context.units.size + state.temporaryVision.size)
        for (unit in context.units.values) {
            if (unit.alive && unit.carriedBy == null) {
                sources.add(VisionSource(unit.ownerPlayerId, unit.position, unit.definition.fogOfWarSightRange))
            }
        }
        for (temp in state.temporaryVision) {
            sources.add(VisionSource(temp.owner, temp.position, 15))
        }
        val vision = AutomaticVision.project(
            prevVisionState,
            context.world.id,
            0L,
            input.map.widthTiles,
            input.map.heightTiles,
            input.map.tileWidth,
            input.map.tileHeight,
            input.players,
            sources,
            rules.shareAlliedVision,
        )
        // Fast path: when quantized vision footprints are 100% identical to the committed step,
        // neither VisionSnapshot.epoch nor PlayerTerrainKnowledge changes for any seat.
        if (prevSnapshots != null && vision.state === prevVisionState) {
            val nextStores = linkedMapOf<String, PlayerTerrainKnowledge>()
            try {
                for (player in input.players) {
                    val id = player.playerId
                    nextStores[id] = oldStores.getValue(id).forkUnchanged(context.world).store
                }
                return AutomaticKnowledgeCommit(nextStores, prevSnapshots, emptyMap(), vision.state)
            } catch (failure: Exception) {
                nextStores.values.forEach { it.close() }
                throw failure
            }
        }

        val groundGids = input.map.groundGids
        val blocking = input.map.blocking
        var groundTypes: List<MovementType>? = null
        val resolvedViews = linkedMapOf<String, VisionSnapshot>()
        val nextStores = linkedMapOf<String, PlayerTerrainKnowledge>()
        val discoveries = linkedMapOf<String, MutableMap<Pair<Int, Int>, Long>>()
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
                    else VisionSnapshot.owned(context.world.id, player, nextEpoch, basicArea, effectiveArea)
                }
                resolvedViews[player] = view
                val old = oldStores.getValue(player)
                val next = if (prevView != null && prevView.effectiveAreaRef === effectiveArea) {
                    old.forkUnchanged(context.world)
                } else {
                    old.projectedFromVisionArea(context.world, effectiveArea, blocking, groundGids)
                }
                nextStores[player] = next.store
                if (next.changes.isNotEmpty()) {
                    val after = next.store.snapshot(context.world)
                    val gTypes = groundTypes ?: input.unitDefinitions.values.flatMap(UnitLocomotion::routeTypes)
                        .filter { it != MovementType.LAND && it != MovementType.AIR }.distinct()
                        .also { groundTypes = it }
                    for (change in next.changes) {
                        if (change.after.visible && (
                                (change.before.lastKnownBlocked != true && change.after.lastKnownBlocked == true) ||
                                    gTypes.any { type ->
                                        !change.before.movementBlocked(type, input.map.tileSets) &&
                                            change.after.movementBlocked(type, input.map.tileSets)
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
            return AutomaticKnowledgeCommit(nextStores, Collections.unmodifiableMap(resolvedViews), discoveries, vision.state)
        } catch (failure: Exception) {
            nextStores.values.forEach { it.close() }
            throw failure
        }
    }

    fun commitAutomaticKnowledge(next: AutomaticKnowledgeCommit) {
        context.knowledgeStores?.values?.forEach { it.close() }
        context.knowledgeStores = next.stores
        context.automaticVisionSnapshots = next.views
        context.currentStepState.automaticVisionState = next.visionState
        context.pendingKnowledgeDiscoveries.clear()
        context.pendingKnowledgeDiscoveries.putAll(next.discoveries)
    }

    fun visionFor(playerId: String): VisionSnapshot? = context.automaticVisionSnapshots?.getValue(playerId)

    fun isVisibleTo(playerId: String, storedPosition: Position, nativeTransportPlacement: Boolean = false): Boolean {
        val view = visionFor(playerId) ?: return true
        val map = checkNotNull(context.currentScenario).map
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
            val map = checkNotNull(context.currentScenario).map
            if (worker.birthRemaining > 0f) {
                return BuildingRouteResolution.Ready(
                    BuildingRoute(listOf(target), context.plannedKnowledgeRevision(worker), context.plannedBuildingRevision(worker)),
                )
            }
            return when (val res = context.resolveBudgetedTacticalRoute(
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
                    BuildingRoute(res.points, context.plannedKnowledgeRevision(worker), context.plannedBuildingRevision(worker)),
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
                context.currentStepState,
                checkNotNull(context.currentScenario),
                ownerPlayerId,
                typeId,
                position,
                nonce,
                paidLedger,
            )
    }

    fun updateConstruction(worker: MutableUnit, input: Scenario, step: Step) {
        val frame = BuildingWorkFrame(
            input,
            context.units,
            step,
            visionFor(worker.ownerPlayerId),
            buildingWorkAccess,
            context.steeringFaultHook,
        )
        val change = context.buildingWork.advanceActivity(worker, frame, checkNotNull(context.productionLedger), context.ordinaryUpgrades)
        context.buildingWork = change.work
        context.productionLedger = change.ledger
        context.ordinaryUpgrades = change.upgrades
        change.reclaimedUnitId?.let { id ->
            val removed = context.units.getValue(id)
            val cargoIds = removed.transportState?.passengerIds
            Transport.onRemoved(removed, context.units, input.map)
            context.spatialIndex.remove(id)
            if (cargoIds != null) {
                for (cid in cargoIds) context.units[cid]?.let(context.spatialIndex::relocate)
            }
            context.missileTargets = context.missileTargets?.remove(id)
            context.buildingTerrain = BuildingTerrain.fromLive(input.map, context.units.values, checkNotNull(context.buildingTerrain))
        }
        change.created?.let { created ->
            if (BuildingWork.isReady(created)) {
                if (created.definition.building != null) recordBuildingConstructed(created.ownerPlayerId)
                else recordUnitProduced(created.ownerPlayerId)
            }
        }
        for (ev in change.events) {
            if (ev.kind == "construction-completed" && ev.unitId != null) {
                val built = context.units[ev.unitId]
                if (built != null) {
                    if (built.definition.building != null) recordBuildingConstructed(built.ownerPlayerId)
                    else recordUnitProduced(built.ownerPlayerId)
                }
            }
        }
        context.pendingEvents += change.events
    }

    fun applyUpgrade(action: Action, unit: MutableUnit, upgradeId: String, cancel: Boolean): ActionResult {
        if (!cancel && unit.definition.production != null && !BuildingWork.isReady(unit))
            return context.commands.reject(action, "factory-under-construction", "The factory must finish construction before accepting an upgrade")
        val upgrades = context.ordinaryUpgrades ?: return context.commands.reject(action, "cannot-upgrade", "Unit cannot upgrade")
        return when (val result = upgrades.request(unit, upgradeId, cancel, checkNotNull(context.productionLedger))) {
            is OrdinaryUpgradeRequest.Rejected -> context.commands.reject(action, result.error.code, result.error.message)
            is OrdinaryUpgradeRequest.Accepted -> ActionResult.Accepted(action.actionId, applyUpgradeChange(result.change))
        }
    }

    fun applyUpgradeChange(change: OrdinaryUpgradeChange): List<Event> {
        context.ordinaryUpgrades = change.upgrades
        context.productionLedger = change.ledger
        return change.events
    }

    fun advanceIncome(unit: MutableUnit, delta: Float) {
        val income = unit.definition.income ?: return
        unit.incomeElapsed += delta
        require(unit.incomeElapsed.isFinite()) { "Income elapsed time must remain finite" }
        if (unit.incomeElapsed > income.period - .1f) {
            unit.incomeElapsed -= income.period
            val mult = context.currentStepState.matchRuntime?.incomeMultiplier
                ?: context.currentScenario?.matchRulesContract?.incomeMultiplier
                ?: 1.0f
            val effectiveCredits = if (income.credits > 0f && mult != 1.0f) income.credits * mult else income.credits
            require(effectiveCredits.isFinite() && effectiveCredits >= 0f) { "Effective income credits must remain finite" }
            context.productionLedger = checkNotNull(context.productionLedger).creditIncome(unit.ownerPlayerId, effectiveCredits)
            if (effectiveCredits > 0f) {
                recordIncomeCredits(unit.ownerPlayerId, effectiveCredits.toDouble())
            }
        }
    }

    fun advanceUpgrade(unit: MutableUnit) {
        val upgrades = context.ordinaryUpgrades ?: return
        context.pendingEvents += applyUpgradeChange(upgrades.advance(unit, checkNotNull(context.productionLedger)))
        context.spatialIndex.relocate(unit)
    }

    fun refundUpgrades(unit: MutableUnit) {
        val upgrades = context.ordinaryUpgrades ?: return
        context.pendingEvents += applyUpgradeChange(upgrades.discard(unit, checkNotNull(context.productionLedger)))
    }

    fun applyProduction(action: Action, unit: MutableUnit, typeId: String, nonce: String?): ActionResult {
        if (unit.definition.production == null) return context.commands.reject(action, "cannot-produce", "Unit cannot produce")
        val exitProfile = unit.definition.production?.exitProfile
        if (unit.definition.productionRequiresCompletedConstruction && !BuildingWork.isReady(unit))
            return context.commands.reject(
                action,
                "factory-under-construction",
                if (exitProfile == FactoryExitProfile.NATIVE_AIR)
                    "The air factory must finish construction before accepting production"
                else "The factory must finish construction before accepting production",
            )
        val ledger = checkNotNull(context.productionLedger) { "A production world requires its registered ledger" }
        val change = if (nonce != null) ledger.enqueue(unit.unitId, typeId, nonce) else ledger.cancel(unit.unitId, typeId)
        return when (change) {
            is ProductionChange.Accepted -> {
                context.productionLedger = change.ledger
                ActionResult.Accepted(
                    action.actionId,
                    listOf(Event(if (nonce != null) "production-queued" else "production-cancelled", unit.unitId)),
                )
            }
            is ProductionChange.Rejected -> when (change.error) {
                ProductionError.UNKNOWN_FACTORY, ProductionError.INACTIVE_FACTORY ->
                    error("An authorized live producer must have an active ledger registration")
                ProductionError.INVALID_TYPE -> context.commands.reject(action, "unsupported-production-type", "Unit cannot produce this type")
                ProductionError.INVALID_NONCE -> context.commands.reject(action, "invalid-unit-nonce", "Unit nonce must be 32 lowercase hexadecimal characters")
                ProductionError.DUPLICATE_NONCE -> context.commands.reject(action, "duplicate-unit-nonce", "Unit nonce has already been used")
                ProductionError.INSUFFICIENT_FUNDS -> context.commands.reject(action, "insufficient-funds", "Insufficient funds")
                ProductionError.EMPTY_QUEUE -> context.commands.reject(action, "empty-production-queue", "No matching production item is queued")
            }
        }
    }

    fun advanceProduction(factory: MutableUnit, input: Scenario) {
        val ledger = checkNotNull(context.productionLedger)
        val production = checkNotNull(factory.definition.production)
        val mobile = production.exitProfile == FactoryExitProfile.AUTHORED_MOBILE
        val map = if (mobile) context.buildingTerrain?.collisionMap ?: input.map else input.map
        val tick = ledger.advance(factory.unitId, production.speedMultiplier, Transport.allowsProductionCompletion(factory, context.units)) { type ->
            !mobile || FactoryExit.mobileBirth(factory, input.unitDefinitions.getValue(type), map) != null
        }
        context.productionLedger = tick.ledger
        tick.completed?.let { completed ->
            UnitRegistration.produced(context.currentStepState, input, factory, completed, map, context.world)
            recordUnitProduced(factory.ownerPlayerId)
        }
    }

    fun unitActionQueue(unit: MutableUnit): List<PendingUnitAction> =
        if (unit.definition.production != null) checkNotNull(context.productionLedger).actionQueue(unit.unitId)
        else unit.customActionState.queue

    fun unitActionHead(unit: MutableUnit): PendingUnitAction? =
        if (unit.definition.production != null) checkNotNull(context.productionLedger).actionAtHead(unit.unitId)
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
            context.productionLedger = checkNotNull(context.productionLedger).replaceActions(unit.unitId, afterQueue)
            unit.customActionState = unit.customActionState.copy(queue = emptyList())
        }
        return result
    }

    private var suppressStatsDuringEliminationSweep: Boolean = false

    val isMatchFinished: Boolean
        get() = context.currentStepState.matchRuntime?.let { it.publishMatchOutcome && it.outcomeKind != MatchOutcomeKind.ONGOING } == true

    fun isPlayerEliminated(playerId: String): Boolean =
        context.currentStepState.matchRuntime?.let {
            it.publishMatchOutcome && it.participants[playerId]?.status == MatchPlayerStatus.ELIMINATED
        } == true

    fun canPlayerSurrender(playerId: String): Boolean {
        val runtime = context.currentStepState.matchRuntime ?: return false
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
        context.currentStepState.matchRuntime = MatchRuntimeState(
            publishMatchOutcome = contract != null,
            winMode = contract?.winMode ?: MatchWinMode.SANDBOX,
            incomeMultiplier = contract?.incomeMultiplier ?: 1.0f,
            initialDistinctTeamCount = teamKeys.size,
            participants = participants,
        )
    }

    private fun recordUnitProduced(ownerPlayerId: String) {
        val stats = context.currentStepState.matchRuntime?.participants?.get(ownerPlayerId) ?: return
        stats.unitsProduced += 1
    }

    internal fun recordBuildingConstructedFromAssist(ownerPlayerId: String) {
        recordBuildingConstructed(ownerPlayerId)
    }

    private fun recordBuildingConstructed(ownerPlayerId: String) {
        val stats = context.currentStepState.matchRuntime?.participants?.get(ownerPlayerId) ?: return
        stats.buildingsConstructed += 1
    }

    private fun recordIncomeCredits(ownerPlayerId: String, credits: Double) {
        val stats = context.currentStepState.matchRuntime?.participants?.get(ownerPlayerId) ?: return
        stats.totalIncomeCredits += credits
    }

    fun onUnitDestroyed(victim: MutableUnit, killerPlayerId: String?) {
        if (suppressStatsDuringEliminationSweep || victim.attachment != null) return
        val runtime = context.currentStepState.matchRuntime ?: return
        val input = context.currentScenario ?: return
        val victimStats = runtime.participants[victim.ownerPlayerId]
        if (victimStats != null) {
            victimStats.unitsLost += 1
        }
        if (killerPlayerId != null && killerPlayerId != victim.ownerPlayerId && !areAllies(input, victim.ownerPlayerId, killerPlayerId)) {
            runtime.participants[killerPlayerId]?.let { it.unitsKilled += 1 }
        }
        val value = estimateUnitAssetValue(victim, input)
        if (value > 0.0) {
            val nowTime = context.simulationTime
            runtime.recentLosses.addLast(
                CombatLossSample(
                    stepIndex = context.stepIndex,
                    simTime = nowTime,
                    victimPlayerId = victim.ownerPlayerId,
                    killerPlayerId = killerPlayerId,
                    assetValue = value,
                ),
            )
            pruneLossWindow(runtime, nowTime)
            runtime.lastCombatLossTime = nowTime
        }
    }

    fun surrenderPlayer(
        playerId: String,
        executionStep: Long,
        executionTime: Double,
        immediateBetweenSteps: Boolean,
    ): List<Event> {
        val runtime = context.currentStepState.matchRuntime ?: return emptyList()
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
        val runtime = context.currentStepState.matchRuntime ?: return
        pruneLossWindow(runtime, nextTime)
        if (!runtime.publishMatchOutcome || runtime.winMode == MatchWinMode.SANDBOX || runtime.outcomeKind != MatchOutcomeKind.ONGOING) {
            return
        }
        val input = checkNotNull(context.currentScenario)
        val newlyEliminated = ArrayList<Pair<MutablePlayerMatchStats, MatchEliminationReason>>()
        for (stats in runtime.participants.values) {
            if (stats.status != MatchPlayerStatus.ACTIVE) continue
            val survives = when (runtime.winMode) {
                MatchWinMode.STANDARD -> hasStandardSurvivalPivot(stats.playerId, input)
                MatchWinMode.ELIMINATION -> hasEliminationSurvival(stats.playerId)
                MatchWinMode.SANDBOX -> true
            }
            if (!survives) {
                val reason = if (runtime.winMode == MatchWinMode.STANDARD) {
                    MatchEliminationReason.LOST_SURVIVAL_PIVOT
                } else {
                    MatchEliminationReason.ELIMINATED_ALL_UNITS
                }
                newlyEliminated += stats to reason
            }
        }
        if (newlyEliminated.isEmpty() && runtime.initialDistinctTeamCount < 2) return
        val events = mutableListOf<Event>()
        for ((stats, reason) in newlyEliminated) {
            eliminateSinglePlayer(runtime, stats, reason, stepIndex, immediateBetweenSteps = false, outEvents = events)
        }
        settleOverallOutcome(runtime, stepIndex, nextTime, events = events)
        if (events.isNotEmpty()) {
            context.pendingEvents += events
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
        val removedScheduled = context.scheduledActions.filter { it.actorPlayerId == playerId }
        for (act in removedScheduled) context.currentStepState.scheduledActionGroups.remove(act)
        context.scheduledActions.removeAll { it.actorPlayerId == playerId }

        val input = checkNotNull(context.currentScenario)
        val prevSuppress = suppressStatsDuringEliminationSweep
        suppressStatsDuringEliminationSweep = true
        try {
            val fieldUnits = context.units.values.filter {
                it.ownerPlayerId == playerId && it.alive && !it.reclaimed && it.attachment == null && it.carriedBy == null
            }
            for (unit in fieldUnits) {
                if (!unit.alive) continue
                if (unit.transportState != null && NautilusMotion.slowDeath(unit)) {
                    Transport.onRemoved(unit, context.units, input.map)
                }
                unit.deathPending = false
                if (unit.health != null) unit.health = 0.0 else unit.destroyedWithoutHealth = true
                context.combat.processDeath(unit, killerPlayerId = null)
            }
            val residualCarriedOrPending = context.units.values.filter {
                it.ownerPlayerId == playerId && it.alive && !it.reclaimed && it.attachment == null
            }
            for (unit in residualCarriedOrPending) {
                if (unit.carriedBy != null) {
                    Transport.onRemoved(unit, context.units, input.map)
                }
                unit.deathPending = false
                if (unit.health != null) unit.health = 0.0 else unit.destroyedWithoutHealth = true
                context.combat.processDeath(unit, killerPlayerId = null)
            }
            UnitAttachments.settleLifecycle(context.currentStepState, input)
            context.missileTargets = context.missileTargets?.refresh(context.orderedUnits())
        } finally {
            suppressStatsDuringEliminationSweep = prevSuppress
        }

        if (immediateBetweenSteps) {
            prepareAutomaticKnowledge()?.let(::commitAutomaticKnowledge)
            val bld = prepareBuildings(context.automaticVisionSnapshots)
            if (bld != null) {
                commitBuildings(bld)
            } else {
                context.buildingTerrain?.let { prev ->
                    context.buildingTerrain = BuildingTerrain.fromLive(input.map, context.units.values, prev)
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
            context.scheduledActions.clear()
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
            context.scheduledActions.clear()
            events += Event("match-ended", displayTeam)
        }
    }

    private fun hasStandardSurvivalPivot(playerId: String, input: Scenario): Boolean {
        for (unit in context.units.values) {
            if (unit.ownerPlayerId != playerId || !unit.alive || unit.reclaimed || unit.attachment != null) continue
            val carrierId = unit.carriedBy
            if (carrierId != null) {
                val carrier = context.units[carrierId] ?: continue
                if (!carrier.alive || carrier.reclaimed) continue
                if (!areAllies(input, playerId, carrier.ownerPlayerId)) continue
                if (BuildingWork.isReady(unit) && isStandardSurvivalDefinition(unit.definition)) {
                    return true
                }
            } else {
                // Isolated unfinished building shells (`constructionProgress < 1f`) never count as survival pivots.
                if (BuildingWork.isReady(unit) && isStandardSurvivalDefinition(unit.definition)) {
                    return true
                }
            }
        }
        return false
    }

    private fun hasEliminationSurvival(playerId: String): Boolean {
        for (unit in context.units.values) {
            if (unit.ownerPlayerId != playerId || !unit.alive || unit.reclaimed || unit.attachment != null) continue
            val carrierId = unit.carriedBy
            if (carrierId == null) return true
            val carrier = context.units[carrierId]
            if (carrier != null && carrier.alive && !carrier.reclaimed) return true
        }
        return false
    }

    fun macroTelemetrySnapshot(): MacroTelemetrySnapshot {
        val input = checkNotNull(context.currentScenario)
        val runtime = context.currentStepState.matchRuntime
        val step = context.stepIndex
        val simTime = context.simulationTime
        if (runtime != null) {
            val cached = runtime.cachedTelemetry
            if (cached != null && runtime.cachedTelemetryStep != Long.MIN_VALUE && step - runtime.cachedTelemetryStep < MACRO_SAMPLE_INTERVAL_TICKS) {
                return cached
            }
        }
        if (runtime != null) pruneLossWindow(runtime, simTime)
        val ledgerBalances = context.productionLedger?.rawPreciseBalances
            ?: context.productionLedger?.balances?.mapValues { it.value.toDouble() }
            ?: emptyMap()
        val incomeMult = (runtime?.incomeMultiplier ?: input.matchRulesContract?.incomeMultiplier ?: 1.0f).toDouble()
        val passiveRateByOwner = HashMap<String, Double>()
        val assetValueByOwner = HashMap<String, Double>()
        for (unit in context.units.values) {
            if (!unit.alive || unit.reclaimed) continue
            if (BuildingWork.isReady(unit)) {
                val inc = unit.definition.income
                if (inc != null && inc.period > 0f && inc.credits > 0f) {
                    val perSec = (inc.credits.toDouble() * incomeMult) * (TICKS_PER_SECOND / inc.period.toDouble())
                    passiveRateByOwner[unit.ownerPlayerId] = (passiveRateByOwner[unit.ownerPlayerId] ?: 0.0) + perSec
                }
            }
            val valEq = estimateUnitAssetValue(unit, input)
            if (valEq > 0.0) {
                assetValueByOwner[unit.ownerPlayerId] = (assetValueByOwner[unit.ownerPlayerId] ?: 0.0) + valEq
            }
        }
        val windowSeconds = minOf(LOSS_WINDOW_SECONDS, maxOf(1.0, simTime / TICKS_PER_SECOND))
        val staleSec = if (runtime == null) {
            simTime / TICKS_PER_SECOND
        } else {
            ((simTime - runtime.lastCombatLossTime).coerceAtLeast(0.0)) / TICKS_PER_SECOND
        }
        val byPlayer = LinkedHashMap<String, MacroTelemetry>()
        for (player in input.players) {
            if (!isParticipantPlayer(player)) continue
            val pid = player.playerId
            val balance = ledgerBalances[pid] ?: 0.0
            val netIncomePerSec = passiveRateByOwner[pid] ?: 0.0
            val economicPower = balance + netIncomePerSec * 30.0
            val totalAssets = assetValueByOwner[pid] ?: 0.0
            var takenLoss = 0.0
            var dealtLoss = 0.0
            if (runtime != null) {
                for (sample in runtime.recentLosses) {
                    if (sample.victimPlayerId == pid) takenLoss += sample.assetValue
                    if (sample.killerPlayerId != null && areAllies(input, pid, sample.killerPlayerId) && !areAllies(input, pid, sample.victimPlayerId)) {
                        dealtLoss += sample.assetValue
                    }
                }
            }
            val lossSlope = takenLoss / windowSeconds
            val momentum = ((dealtLoss - takenLoss) / (dealtLoss + takenLoss + 1000.0)).coerceIn(-1.0, 1.0)
            byPlayer[pid] = MacroTelemetry(
                economicPower = economicPower,
                totalAssetValue = totalAssets,
                recentLossSlopePerSec = lossSlope,
                combatMomentum = momentum,
                stalemateSeconds = staleSec,
            )
        }
        val snapshot = MacroTelemetrySnapshot(
            sampledAtStep = step,
            sampledAtTime = simTime / TICKS_PER_SECOND,
            byPlayer = byPlayer,
        )
        if (runtime != null) {
            runtime.cachedTelemetry = snapshot
            runtime.cachedTelemetryStep = step
        }
        return snapshot
    }

    private fun pruneLossWindow(runtime: MatchRuntimeState, currentSimTime: Double) {
        val cutoff = currentSimTime - LOSS_WINDOW_TICKS
        while (runtime.recentLosses.isNotEmpty() && runtime.recentLosses.first().simTime < cutoff) {
            runtime.recentLosses.removeFirst()
        }
    }

    private fun estimateUnitAssetValue(unit: MutableUnit, input: Scenario): Double {
        val def = unit.definition
        val baseCost = def.build?.price
            ?: def.siteConstruction?.price
            ?: def.construction?.price
            ?: input.maintenanceContract?.basePrices?.get(unit.typeId)
            ?: 0L
        if (baseCost <= 0L) return 0.0
        val completionFactor = unit.constructionProgress.coerceIn(0f, 1f).toDouble()
        return baseCost.toDouble() * completionFactor
    }

    companion object {
        private const val TICKS_PER_SECOND = 60.0
        private const val MACRO_SAMPLE_INTERVAL_TICKS = 120L // 2.0s @ 60Hz
        private const val LOSS_WINDOW_SECONDS = 15.0
        private const val LOSS_WINDOW_TICKS = LOSS_WINDOW_SECONDS * TICKS_PER_SECOND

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

        internal fun isStandardSurvivalDefinition(def: UnitDefinition): Boolean =
            def.production != null || def.builder != null || def.id.equals("commandCenter", ignoreCase = true)
    }
}

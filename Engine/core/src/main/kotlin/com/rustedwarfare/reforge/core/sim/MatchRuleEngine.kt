package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MovementType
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
            context.productionLedger = checkNotNull(context.productionLedger).creditIncome(unit.ownerPlayerId, income.credits)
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

    /** Hook invoked on combat/environment death settlement; populated with match stats & elimination in ENG-P018-004. */
    @Suppress("UNUSED_PARAMETER")
    fun onUnitDestroyed(victim: MutableUnit, killerPlayerId: String?) = Unit

    companion object {
        /** Namespace is a fixed public content capability, never a query of live factories or queues. */
        fun productionNamespaceEnabled(input: Scenario): Boolean =
            input.unitDefinitions.values.any { it.production != null }

        fun constructionNamespaceEnabled(input: Scenario): Boolean =
            input.unitDefinitions.values.any { it.builder != null || it.maintenance != null }
    }
}

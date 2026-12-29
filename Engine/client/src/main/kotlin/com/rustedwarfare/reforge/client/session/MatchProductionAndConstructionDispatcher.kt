package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.BuildAction
import com.rustedwarfare.reforge.core.sim.CancelBlueprintAction
import com.rustedwarfare.reforge.core.sim.CancelConstructionAction
import com.rustedwarfare.reforge.core.sim.CancelProductionAction
import com.rustedwarfare.reforge.core.sim.CancelUpgradeAction
import com.rustedwarfare.reforge.core.sim.ConstructionPreviewState
import com.rustedwarfare.reforge.core.sim.EraseDestroyedRecordAction
import com.rustedwarfare.reforge.core.sim.ExpediteBlueprintAction
import com.rustedwarfare.reforge.core.sim.PlaceBlueprintAction
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.RebuildDestroyedAction
import com.rustedwarfare.reforge.core.sim.ReclaimUnitAction
import com.rustedwarfare.reforge.core.sim.RepairUnitAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UpgradeAction
import java.util.UUID
import com.rustedwarfare.reforge.client.*

/**
 * Production, upgrade, construction, maintenance, and global blueprint order dispatch
 * extracted from [MatchOrderDispatcher].
 */
internal class MatchProductionAndConstructionDispatcher(
    private val host: OrderDispatcherHost,
    private val owner: MatchOrderDispatcher,
) {
    private val productionTypeIds: List<String> get() = host.actionMenu.production.map { it.typeId }

    private fun selectedProducibleFactoryIds(typeId: String): List<String> {
        if (!host.isOpen || host.selectedIds.isEmpty()) return emptyList()
        val unitsById = host.frame.unitsById
        val primary = host.selectedId
        val eligible = ArrayList<String>(host.selectedIds.size)
        for (sid in host.selectedIds) {
            val u = unitsById[sid] ?: continue
            if (!host.isControllable(u)) continue
            val def = host.scenario.unitDefinitions[u.typeId] ?: continue
            if (u.constructionProgress < 1f && def.productionRequiresCompletedConstruction) continue
            if (typeId in def.production?.unitTypeIds.orEmpty()) {
                eligible += sid
            }
        }
        eligible.sortWith(compareBy<String> { if (it == primary) 0 else 1 }.thenBy { it })
        return eligible
    }

    fun produce(typeId: String? = productionTypeIds.firstOrNull()): ActionResult? {
        owner.lastProductionPartialShortFunds = false
        val type = typeId?.takeIf { it in productionTypeIds } ?: return null
        val factoryIds = selectedProducibleFactoryIds(type)
        if (factoryIds.isEmpty()) {
            val fallback = host.selectedId ?: return null
            return host.submitAction(
                ProduceAction(
                    host.nextActionId(),
                    host.localPlayerId,
                    fallback,
                    type,
                    UUID.randomUUID().toString().replace("-", ""),
                    host.world,
                ),
            )
        }
        if (factoryIds.size == 1) {
            return host.submitAction(
                ProduceAction(
                    host.nextActionId(),
                    host.localPlayerId,
                    factoryIds.first(),
                    type,
                    UUID.randomUUID().toString().replace("-", ""),
                    host.world,
                ),
            )
        }
        var lastAccepted: ActionResult? = null
        var firstRejected: ActionResult? = null
        var acceptedCount = 0
        var shortFundsCount = 0
        val unitPrice = host.scenario.unitDefinitions[type]?.build?.price
        var remainingFunds: Long? = host.observation.balance ?: host.observation.credits?.toLong()
        val batchMulti = !host.evidence.capturesObservations
        for (fid in factoryIds) {
            // Once at least one factory succeeded and remaining funds cannot afford the next factory,
            // stop early without emitting duplicate core insufficient-funds rejections.
            if (acceptedCount > 0 && unitPrice != null && remainingFunds != null && remainingFunds < unitPrice) {
                shortFundsCount++
                break
            }
            val res = host.submitAction(
                ProduceAction(
                    host.nextActionId(),
                    host.localPlayerId,
                    fid,
                    type,
                    UUID.randomUUID().toString().replace("-", ""),
                    host.world,
                ),
                deferPublish = batchMulti,
            )
            when (res) {
                is ActionResult.Accepted -> {
                    acceptedCount++
                    lastAccepted = res
                    if (unitPrice != null && remainingFunds != null) {
                        remainingFunds -= unitPrice
                    }
                }
                is ActionResult.Rejected -> {
                    if (firstRejected == null) firstRejected = res
                    if (res.error.code == "insufficient-funds") {
                        shortFundsCount++
                        break
                    }
                }
            }
        }
        if (batchMulti) {
            host.publishFrameNow()
        }
        if (acceptedCount > 0 && shortFundsCount > 0) {
            owner.lastProductionPartialShortFunds = true
            host.updateFeedback("insufficient-funds", rejected = true)
            return lastAccepted
        }
        if (acceptedCount > 0) {
            host.updateFeedback("production-queued", rejected = false)
            return lastAccepted
        }
        return firstRejected
    }

    fun cancelProduction(
        typeId: String? = productionTypeIds.firstOrNull(),
        singleFactoryOnly: Boolean = false,
    ): ActionResult? {
        val type = typeId?.takeIf { it in productionTypeIds } ?: return null
        val factoryIds = selectedProducibleFactoryIds(type)
        if (singleFactoryOnly || factoryIds.size <= 1) {
            val fid = host.selectedId?.takeIf { it in factoryIds } ?: factoryIds.firstOrNull() ?: host.selectedId ?: return null
            return host.submitAction(
                CancelProductionAction(
                    host.nextActionId(),
                    host.localPlayerId,
                    fid,
                    type,
                    host.world,
                ),
            )
        }
        val queuesByFactoryId = host.observation.factoryQueues.associateBy { it.factoryId }
        val factoriesWithItem = factoryIds.filter { fid ->
            queuesByFactoryId[fid]?.items?.any { it.typeId == type } == true
        }
        val targets = factoriesWithItem.ifEmpty { listOf(factoryIds.first()) }
        var lastAccepted: ActionResult? = null
        var lastResult: ActionResult? = null
        val batchMulti = targets.size > 1 && !host.evidence.capturesObservations
        for (fid in targets) {
            val res = host.submitAction(
                CancelProductionAction(
                    host.nextActionId(),
                    host.localPlayerId,
                    fid,
                    type,
                    host.world,
                ),
                deferPublish = batchMulti,
            )
            lastResult = res
            if (res is ActionResult.Accepted) lastAccepted = res
        }
        if (batchMulti) {
            host.publishFrameNow()
        }
        return lastAccepted ?: lastResult
    }

    fun reclaimTargetAt(position: Position): String? {
        if (!hasSelectedMaintainer()) return null
        val id = host.unitAt(position)
        return host.observation.units.singleOrNull { it.unitId == id && maintenanceTarget(it, reclaim = true) }?.unitId
    }

    fun reclaim(position: Position, append: Boolean = false): ActionResult? =
        reclaim(reclaimTargetAt(position) ?: "", append)

    fun reclaim(targetUnitId: String, append: Boolean = false): ActionResult? {
        owner.lastCommandBatch = null
        if (!hasSelectedMaintainer()) return null
        val target = host.observation.units.singleOrNull {
            it.unitId == targetUnitId && maintenanceTarget(it, reclaim = true)
        }
        if (target == null) {
            host.updateFeedback(if (hasSelectedNativeMaintainer()) "Select own unit" else "Select own building", rejected = false)
            return null
        }
        return owner.dispatch(applicable = { worker -> canMaintainTarget(worker, target, reclaim = true) }) { worker ->
            ReclaimUnitAction(host.nextActionId(), host.localPlayerId, worker, target.unitId, host.world, append = append)
        }
    }

    fun repairTargetAt(position: Position): String? {
        if (!host.actionMenu.canRepair) return null
        val id = host.unitAt(position)
        return host.observation.units.singleOrNull {
            it.unitId == id && it.unitId !in host.selectedIds && maintenanceTarget(it, reclaim = false, explicit = true)
        }?.unitId
    }

    fun repair(targetUnitId: String, append: Boolean = false): ActionResult? {
        owner.lastCommandBatch = null
        if (!host.actionMenu.canRepair) return null
        val target = host.observation.units.singleOrNull {
            it.unitId == targetUnitId && it.unitId !in host.selectedIds &&
                maintenanceTarget(it, reclaim = false, explicit = true)
        }
        if (target == null) {
            host.updateFeedback("Select repairable unit", rejected = false)
            return null
        }
        return owner.dispatch(applicable = { worker -> canMaintainTarget(worker, target, reclaim = false, explicit = true) }) { worker ->
            RepairUnitAction(host.nextActionId(), host.localPlayerId, worker, target.unitId, host.world, append = append)
        }
    }

    fun build(
        typeId: String,
        position: Position,
        append: Boolean = false,
        checkQueuedSelfOverlap: Boolean = false,
        clearSelectionOnSingle: Boolean = !append,
    ): ActionResult? {
        owner.lastCommandBatch = null
        if (!hasSelectedConstructor(typeId)) return null
        val preview = previewConstruction(
                typeId = typeId,
                order = position,
                checkQueuedSelfOverlap = checkQueuedSelfOverlap,
                replacingSelectedQueue = !append,
            )
        if (preview?.state == PlacementState.BLOCKED) {
            host.updateFeedback(preview.message ?: "construction-unavailable", rejected = false)
            return null
        }
        val result = owner.dispatch { worker ->
            BuildAction(
                host.nextActionId(),
                host.localPlayerId,
                worker,
                typeId,
                position,
                UUID.randomUUID().toString().replace("-", ""),
                host.world,
                append = append,
                worldId = host.activeWorldId,
            )
        }
        if (clearSelectionOnSingle && checkNotNull(owner.lastCommandBatch).accepted > 0) host.clearSelection()
        return result
    }

    fun hasSelectedMaintainer(): Boolean = hasSelectedNativeMaintainer() ||
        host.isOpen && host.scenario.maintenanceContract != null && host.observation.units.any { unit ->
            unit.unitId in host.selectedIds && host.isControllable(unit) && unit.typeId == "builder" &&
                host.scenario.unitDefinitions.getValue(unit.typeId).builder != null
        }

    fun previewConstruction(
        typeId: String,
        order: Position,
        checkQueuedSelfOverlap: Boolean = true,
        replacingSelectedQueue: Boolean = false,
    ): ConstructionPreview? {
        if (host.actionMenu.construction.none { it.typeId == typeId } || !order.x.isFinite() || !order.y.isFinite()) return null
        val corePreview = host.observation.previewConstruction(
            typeId = typeId,
            order = order,
            unitDefinitions = host.scenario.unitDefinitions,
            constructorUnitIds = host.selectedIds,
            checkQueuedSelfOverlap = checkQueuedSelfOverlap,
            replacingConstructorQueue = replacingSelectedQueue,
        ) ?: return null
        return ConstructionPreview(
            typeId = corePreview.typeId,
            position = corePreview.position,
            state = when (corePreview.state) {
                ConstructionPreviewState.CLEAR -> PlacementState.CLEAR
                ConstructionPreviewState.BLOCKED -> PlacementState.BLOCKED
                ConstructionPreviewState.UNEXPLORED -> PlacementState.UNEXPLORED
            },
            cells = corePreview.cells,
            message = if (com.rustedwarfare.reforge.client.assets.UiStrings.currentLanguage ==
                com.rustedwarfare.reforge.client.assets.UiLanguage.ZH) corePreview.messageZh ?: corePreview.message else corePreview.message,
        )
    }

    fun previewBlueprint(
        typeId: String,
        order: Position,
        checkQueuedSelfOverlap: Boolean = true,
    ): ConstructionPreview? {
        if (!host.isOpen || !order.x.isFinite() || !order.y.isFinite()) return null
        if (!BlueprintPlanningModel.isBlueprintPlaceableType(typeId, host.scenario.unitDefinitions)) return null
        val corePreview = host.observation.previewConstruction(
            typeId = typeId,
            order = order,
            unitDefinitions = host.scenario.unitDefinitions,
            constructorUnitIds = emptySet(),
            checkQueuedSelfOverlap = checkQueuedSelfOverlap,
            replacingConstructorQueue = false,
        ) ?: return null
        return ConstructionPreview(
            typeId = corePreview.typeId,
            position = corePreview.position,
            state = when (corePreview.state) {
                ConstructionPreviewState.CLEAR -> PlacementState.CLEAR
                ConstructionPreviewState.BLOCKED -> PlacementState.BLOCKED
                ConstructionPreviewState.UNEXPLORED -> PlacementState.UNEXPLORED
            },
            cells = corePreview.cells,
            message = if (com.rustedwarfare.reforge.client.assets.UiStrings.currentLanguage ==
                com.rustedwarfare.reforge.client.assets.UiLanguage.ZH) corePreview.messageZh ?: corePreview.message else corePreview.message,
        )
    }

    fun placeBlueprints(placements: List<BlueprintPlacementRequest>): ActionResult? {
        if (!host.isOpen || placements.isEmpty()) return null
        return host.submitAction(
            PlaceBlueprintAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                placements = placements,
                world = host.world,
                worldId = host.activeWorldId,
            ),
        )
    }

    fun cancelBlueprints(
        blueprintIds: Set<String> = emptySet(),
        areaMin: Position? = null,
        areaMax: Position? = null,
    ): ActionResult? {
        if (!host.isOpen) return null
        if (blueprintIds.isEmpty() && (areaMin == null || areaMax == null)) return null
        val res = host.submitAction(
            CancelBlueprintAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                blueprintIds = blueprintIds,
                areaMin = areaMin,
                areaMax = areaMax,
                world = host.world,
                worldId = host.activeWorldId,
            ),
        )
        val selBp = host.selectedBlueprintId
        if (selBp != null && host.observation.constructionBlueprints.none { it.blueprintId == selBp }) {
            host.clearBlueprintSelection()
        }
        return res
    }

    fun expediteBlueprint(
        blueprintId: String,
        builderUnitIds: List<String>,
        append: Boolean = false,
    ): ActionResult? {
        if (!host.isOpen || builderUnitIds.isEmpty()) return null
        return host.submitAction(
            ExpediteBlueprintAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                blueprintId = blueprintId,
                builderUnitIds = builderUnitIds,
                world = host.world,
                append = append,
                worldId = host.activeWorldId,
            ),
        )
    }

    fun rebuildDestroyed(
        recordIds: Set<String> = emptySet(),
        areaMin: Position? = null,
        areaMax: Position? = null,
        forceBaseTier: Boolean = false,
    ): ActionResult? {
        if (!host.isOpen) return null
        if (recordIds.isEmpty() && (areaMin == null || areaMax == null)) return null
        return host.submitAction(
            RebuildDestroyedAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                recordIds = recordIds,
                areaMin = areaMin,
                areaMax = areaMax,
                forceBaseTier = forceBaseTier,
                world = host.world,
                worldId = host.activeWorldId,
            ),
        )
    }

    fun eraseDestroyedRecords(
        recordIds: Set<String> = emptySet(),
        areaMin: Position? = null,
        areaMax: Position? = null,
    ): ActionResult? {
        if (!host.isOpen) return null
        if (recordIds.isEmpty() && (areaMin == null || areaMax == null)) return null
        return host.submitAction(
            EraseDestroyedRecordAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                recordIds = recordIds,
                areaMin = areaMin,
                areaMax = areaMax,
                world = host.world,
                worldId = host.activeWorldId,
            ),
        )
    }

    fun deleteSelected(): ActionResult? {
        if (!host.isOpen) return null
        host.selectedBlueprintId?.let { bpId ->
            return cancelBlueprints(blueprintIds = setOf(bpId))
        }
        if (canCancelConstruction()) {
            return cancelConstruction()
        }
        val primary = host.selectedId?.let { host.frame.unitsById[it] } ?: return null
        if (!primary.alive || primary.ownerPlayerId != host.localPlayerId || primary.constructionProgress < 1f) return null
        val def = host.scenario.unitDefinitions[primary.typeId] ?: return null
        if (def.building == null) return null
        val workerId = BlueprintPlanningModel.findBestReclaimBuilderForBuilding(
            observation = host.observation,
            localPlayerId = host.localPlayerId,
            selectedIds = host.selectedIds,
            targetUnitId = primary.unitId,
            targetPos = primary.position,
            definitions = host.scenario.unitDefinitions,
        ) ?: return null
        return host.submitAction(
            ReclaimUnitAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                unitId = workerId,
                targetUnitId = primary.unitId,
                world = host.world,
                append = false,
            ),
        )
    }

    private fun selectedSameTypeUpgradeTargetIds(actionKey: String): List<String> {
        if (!host.isOpen) return emptyList()
        val primary = host.selectedId ?: return emptyList()
        val primaryUnit = host.frame.unitsById[primary] ?: return emptyList()
        val primaryTypeId = primaryUnit.typeId
        val primaryDef = host.scenario.unitDefinitions[primaryTypeId] ?: return emptyList()
        if (primaryDef.upgrades?.actions?.none { it.actionKey == actionKey } != false) return emptyList()
        val requiresCompletedBeforeUpgrade = primaryDef.className == "AuthoredBuilding" ||
            primaryDef.production != null
        val eligible = ArrayList<String>(host.selectedIds.size)
        for (id in host.selectedIds) {
            val unit = host.frame.unitsById[id] ?: continue
            if (!unit.alive || !host.isControllable(unit) || unit.typeId != primaryTypeId) continue
            if (requiresCompletedBeforeUpgrade && unit.constructionProgress < 1f) continue
            eligible += id
        }
        eligible.sortWith(compareBy<String> { if (it == primary) 0 else 1 }.thenBy { it })
        return eligible
    }

    fun upgrade(actionKey: String): ActionResult? {
        owner.lastUpgradePartialShortFunds = false
        val profile = host.actionMenu.upgrades.map { it.profile }.firstOrNull { it.actionKey == actionKey } ?: return null
        val sameTypeIds = selectedSameTypeUpgradeTargetIds(profile.actionKey)
        if (sameTypeIds.isEmpty()) {
            val fallback = host.selectedId ?: return null
            return host.submitAction(UpgradeAction(host.nextActionId(), host.localPlayerId, fallback, profile.actionKey, host.world))
        }
        val queuesByUnitId = host.observation.upgradeQueues.associateBy { it.unitId }
        val idleTargets = sameTypeIds.filter { uid -> queuesByUnitId[uid]?.items.isNullOrEmpty() }
        if (idleTargets.isEmpty()) {
            return host.submitAction(
                UpgradeAction(host.nextActionId(), host.localPlayerId, sameTypeIds.first(), profile.actionKey, host.world),
            )
        }
        if (idleTargets.size == 1) {
            return host.submitAction(
                UpgradeAction(host.nextActionId(), host.localPlayerId, idleTargets.first(), profile.actionKey, host.world),
            )
        }
        var lastAccepted: ActionResult? = null
        var firstRejected: ActionResult? = null
        var acceptedCount = 0
        var shortFundsCount = 0
        val upgradePrice = profile.price
        var remainingFunds: Long? = host.observation.balance ?: host.observation.credits?.toLong()
        val batchMulti = !host.evidence.capturesObservations
        for (uid in idleTargets) {
            if (acceptedCount > 0 && upgradePrice > 0L && remainingFunds != null && remainingFunds < upgradePrice) {
                shortFundsCount++
                break
            }
            val res = host.submitAction(
                UpgradeAction(host.nextActionId(), host.localPlayerId, uid, profile.actionKey, host.world),
                deferPublish = batchMulti,
            )
            when (res) {
                is ActionResult.Accepted -> {
                    acceptedCount++
                    lastAccepted = res
                    if (remainingFunds != null) {
                        remainingFunds -= upgradePrice
                    }
                }
                is ActionResult.Rejected -> {
                    if (firstRejected == null) firstRejected = res
                    if (res.error.code == "insufficient-funds") {
                        shortFundsCount++
                        break
                    }
                }
            }
        }
        if (batchMulti) {
            host.publishFrameNow()
        }
        if (acceptedCount > 0 && shortFundsCount > 0) {
            owner.lastUpgradePartialShortFunds = true
            host.updateFeedback("insufficient-funds", rejected = true)
            return lastAccepted
        }
        if (acceptedCount > 0) {
            host.updateFeedback("upgrade-queued", rejected = false)
            return lastAccepted
        }
        return firstRejected
    }

    fun cancelUpgrade(actionKey: String, singleUnitOnly: Boolean = false): ActionResult? {
        val profile = host.actionMenu.upgrades.map { it.profile }.firstOrNull { it.actionKey == actionKey } ?: return null
        val sameTypeIds = selectedSameTypeUpgradeTargetIds(profile.actionKey)
        if (singleUnitOnly || sameTypeIds.size <= 1) {
            val uid = host.selectedId?.takeIf { it in sameTypeIds } ?: sameTypeIds.firstOrNull() ?: host.selectedId ?: return null
            return host.submitAction(CancelUpgradeAction(host.nextActionId(), host.localPlayerId, uid, profile.actionKey, host.world))
        }
        val queuesByUnitId = host.observation.upgradeQueues.associateBy { it.unitId }
        val queuedTargets = sameTypeIds.filter { uid ->
            queuesByUnitId[uid]?.items?.any { it.actionKey == profile.actionKey } == true
        }
        val targets = queuedTargets.ifEmpty { listOf(sameTypeIds.first()) }
        var lastAccepted: ActionResult? = null
        var lastResult: ActionResult? = null
        val batchMulti = targets.size > 1 && !host.evidence.capturesObservations
        for (uid in targets) {
            val res = host.submitAction(
                CancelUpgradeAction(host.nextActionId(), host.localPlayerId, uid, profile.actionKey, host.world),
                deferPublish = batchMulti,
            )
            lastResult = res
            if (res is ActionResult.Accepted) lastAccepted = res
        }
        if (batchMulti) {
            host.publishFrameNow()
        }
        return lastAccepted ?: lastResult
    }

    fun canCancelConstruction(): Boolean {
        if (!host.isOpen) return false
        val primary = host.selectedId?.let { host.frame.unitsById[it] } ?: return false
        return host.isControllable(primary) && primary.constructionProgress < 1f &&
            host.scenario.unitDefinitions[primary.typeId]?.building != null
    }

    fun cancelConstruction(): ActionResult? {
        if (!canCancelConstruction()) return null
        val unitId = checkNotNull(host.selectedId)
        return host.submitAction(CancelConstructionAction(host.nextActionId(), host.localPlayerId, unitId, host.world))
    }

    fun hasSelectedConstructor(typeId: String): Boolean = host.isOpen &&
        (host.scenario.nukesEnabled || host.scenario.unitDefinitions[typeId]?.nuclearSilo == null) &&
        host.observation.units.any { unit ->
            unit.unitId in host.selectedIds && host.isControllable(unit) &&
                typeId in host.scenario.unitDefinitions.getValue(unit.typeId).builder?.buildingTypeIds.orEmpty()
        }

    fun hasSelectedNativeMaintainer(): Boolean = host.isOpen && host.observation.units.any { unit ->
        unit.unitId in host.selectedIds && host.isControllable(unit) &&
            host.scenario.unitDefinitions.getValue(unit.typeId).maintenance != null
    }

    fun maintenanceTarget(target: UnitObservation, reclaim: Boolean, explicit: Boolean = false): Boolean =
        host.observation.units.any { it.unitId in host.selectedIds && canMaintainTarget(it, target, reclaim, explicit) }

    fun canMaintainTarget(
        worker: UnitObservation,
        target: UnitObservation,
        reclaim: Boolean,
        explicit: Boolean = false,
    ): Boolean {
        if (!host.isControllable(worker) || worker.carriedBy != null || worker.constructionProgress < 1f ||
            worker.unitId == target.unitId || !target.alive || target.carriedBy != null ||
            target.attachment != null || target.health == null
        ) return false
        val workerType = host.scenario.unitDefinitions.getValue(worker.typeId)
        val targetType = host.scenario.unitDefinitions.getValue(target.typeId)
        val stockBuilding = host.scenario.maintenanceContract?.basePrices?.containsKey(target.typeId) == true
        if (workerType.maintenance == null) {
            return worker.typeId == "builder" && workerType.builder != null && target.ownerPlayerId == host.localPlayerId &&
                targetType.building != null && stockBuilding
        }
        val authored = workerType.authoredMaintenance
        if (reclaim) {
            return authored?.canReclaim != false && target.ownerPlayerId == host.localPlayerId &&
                (targetType.build != null || targetType.construction != null || targetType.reclaimPrice != null || stockBuilding)
        }
        val ownTeam = host.scenario.players.single { it.playerId == host.localPlayerId }.teamId
        val friendly = target.ownerPlayerId == host.localPlayerId || ownTeam != null &&
            host.scenario.players.single { it.playerId == target.ownerPlayerId }.teamId == ownTeam
        return authored?.let { friendly && it.canRepair(targetType) } ?: (explicit || friendly)
    }
}

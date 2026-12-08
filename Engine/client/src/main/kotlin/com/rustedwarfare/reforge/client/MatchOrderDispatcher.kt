package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.sim.Action
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AmphibiousFlightAction
import com.rustedwarfare.reforge.core.sim.AttackAction
import com.rustedwarfare.reforge.core.sim.AttackMoveAction
import com.rustedwarfare.reforge.core.sim.BlinkTarget
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.BuildAction
import com.rustedwarfare.reforge.core.sim.CancelBlueprintAction
import com.rustedwarfare.reforge.core.sim.CancelConstructionAction
import com.rustedwarfare.reforge.core.sim.CancelProductionAction
import com.rustedwarfare.reforge.core.sim.CancelUpgradeAction
import com.rustedwarfare.reforge.core.sim.ConstructionPlacement
import com.rustedwarfare.reforge.core.sim.ConstructionPreviewState
import com.rustedwarfare.reforge.core.sim.ExpediteBlueprintAction
import com.rustedwarfare.reforge.core.sim.GuardAction
import com.rustedwarfare.reforge.core.sim.HoldPositionAction
import com.rustedwarfare.reforge.core.sim.LoadAction
import com.rustedwarfare.reforge.core.sim.LoadDirection
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MoveArrival
import com.rustedwarfare.reforge.core.sim.PatrolAction
import com.rustedwarfare.reforge.core.sim.PlaceBlueprintAction
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.RebuildDestroyedAction
import com.rustedwarfare.reforge.core.sim.ReclaimUnitAction
import com.rustedwarfare.reforge.core.sim.RepairUnitAction
import com.rustedwarfare.reforge.core.sim.ResumeConstructionAction
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.StopAction
import com.rustedwarfare.reforge.core.sim.SubmarineDepthAction
import com.rustedwarfare.reforge.core.sim.UnitAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnloadAction
import com.rustedwarfare.reforge.core.sim.UpgradeAction
import com.rustedwarfare.reforge.core.sim.WorldHandle
import java.util.Locale
import java.util.UUID
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Narrow internal host seam allowing [MatchOrderDispatcher] to issue all tactical, production,
 * construction, maintenance, upgrade, transport, and special unit commands cleanly (`ENG-P024-006`).
 */
internal interface OrderDispatcherHost {
    val isOpen: Boolean
    val localPlayerId: String
    val scenario: Scenario
    val world: WorldHandle
    val frame: SandboxFrame
    val observation: PlayerObservation
    val actionMenu: ActionMenuView
    val selectedId: String?
    val selectedIds: Set<String>
    val selectedBlueprintId: String?
    val selectionRevision: Long
    val nextStep: Long
    val feedback: String
    val rejectedFeedback: Boolean
    val evidence: ClientEvidence
    fun isControllable(unit: UnitObservation): Boolean
    fun unitTitle(typeId: String): String
    fun unitAt(position: Position, selectionOnly: Boolean = false): String?
    fun clearSelection()
    fun clearBlueprintSelection()
    fun nextActionId(): String
    fun requestGroupMove(members: Set<String>, target: Position, cohortEscort: Boolean): GroupMoveRequest?
    fun submitAction(action: Action, moveGroup: GroupMoveRequest? = null, deferPublish: Boolean = false): ActionResult
    fun publishFrameNow()
    fun updateFeedback(message: String, rejected: Boolean = false)
    fun emitOrderRipple(position: Position, kind: OrderRippleKind) {}
}

/**
 * Deep module owning all gameplay order dispatch, batch execution, construction/ground-action
 * previewing, pending transport unload tracking, and player-facing feedback formatting (`ENG-P024-006`).
 */
internal class MatchOrderDispatcher(
    private val host: OrderDispatcherHost,
) {
    var lastCommandBatch: SelectionCommandBatch? = null
        private set

    var lastProductionPartialShortFunds: Boolean = false
        private set

    var lastUpgradePartialShortFunds: Boolean = false
        private set

    private var arrivalCommandStep = 0L
    private val pendingUnloadTargets = LinkedHashMap<String, Position>()
    private val immobileMoveMembers = mutableSetOf<String>()

    val hasPendingUnloadTargets: Boolean
        get() = pendingUnloadTargets.isNotEmpty()

    fun hasPendingUnload(unitId: String?): Boolean = unitId != null && unitId in pendingUnloadTargets

    fun canTargetUnload(): Boolean {
        val tr = host.actionMenu.transportAction ?: return false
        val uid = host.selectedId ?: return false
        val unit = host.frame.unitsById[uid]?.takeIf { it.alive } ?: return false
        return tr.unloading && tr.passengerCount > 0 && canMove(unit)
    }

    val selectedArrivals: List<MoveArrival>
        get() {
            val obs = host.observation
            val values = obs.units.filter { it.ownerPlayerId == obs.playerId && it.unitId in host.selectedIds }
                .mapNotNull { it.moveArrival }.filter { it.stepIndex >= arrivalCommandStep }
            val latest = values.maxOfOrNull { it.stepIndex } ?: return emptyList()
            return values.takeIf { obs.stepIndex - latest < 180L }.orEmpty()
        }

    val moveArrivalMarker: MoveArrival?
        get() = selectedArrivals.singleOrNull().takeIf { host.selectedIds.size == 1 }

    val playerFeedback: String
        get() {
            val arrivals = selectedArrivals
            val immobile = host.selectedIds.count { it in immobileMoveMembers }
            if ((!host.rejectedFeedback || immobile > 0) && arrivals.isNotEmpty()) {
                return if (host.selectedIds.size > 1) {
                    "${arrivals.size} units stopped near target" + if (immobile == 0) "" else {
                        "; $immobile ${if (immobile == 1) "unit" else "units"} cannot move"
                    }
                } else {
                    "Reached nearest accessible position; ${String.format(Locale.ROOT, "%.1f", arrivals.single().distance)} from target"
                }
            }
            val feedback = host.feedback
            return when {
                feedback.startsWith("Selected ") -> if (host.selectedIds.size > 1) "${host.selectedIds.size} units selected"
                else host.observation.units.firstOrNull { it.unitId == host.selectedId }?.let { "${host.unitTitle(it.typeId)} selected" }
                    ?: "No selection"
                feedback == "insufficient-funds" || feedback == "construction-insufficient-funds" -> "Insufficient funds"
                feedback == "construction-unavailable" -> "Cannot build here"
                feedback.substringBefore(';') == "construction-queue-full" -> "Construction queue is full"
                feedback == "production-queued" -> "Added to production queue"
                feedback == "production-cancelled" -> "Production cancelled; funds returned"
                feedback == "empty-production-queue" -> "Production queue is empty"
                feedback == "path-unreachable" -> "Destination is unreachable"
                feedback == "immobile-unit" -> "Unit cannot move"
                feedback == "invalid-target" -> "Target is outside the map"
                feedback.startsWith("No destination for ") -> feedback
                feedback == "action-target-out-of-range" -> "Location too far"
                feedback == "action-target-impassable" -> "Invalid map location (must be passable by HOVER)"
                feedback == "unit-action-cooldown" -> "Action is cooling down"
                feedback == "unit-produced" -> "Unit created"
                feedback == "unit-damaged" -> "Unit under attack"
                feedback == "unit-died" -> "Unit destroyed"
                feedback in setOf("Ready", "Accepted", "No selection", "Match closed") -> feedback
                feedback.startsWith("Group ") || feedback.startsWith("Accepted ") || feedback.startsWith("Added ") ->
                    feedback.substringBefore(';')
                host.rejectedFeedback -> "Order unavailable"
                else -> "Order received"
            }
        }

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

    private fun selectedRallyCapableFactoryIds(): List<String> {
        if (!host.isOpen || host.selectedIds.isEmpty()) return emptyList()
        val unitsById = host.frame.unitsById
        val primary = host.selectedId
        val eligible = ArrayList<String>(host.selectedIds.size)
        for (sid in host.selectedIds) {
            val u = unitsById[sid] ?: continue
            if (!host.isControllable(u) || u.constructionProgress < 1f) continue
            if (host.scenario.unitDefinitions[u.typeId]?.production?.rallyEnabled == true) {
                eligible += sid
            }
        }
        eligible.sortWith(compareBy<String> { if (it == primary) 0 else 1 }.thenBy { it })
        return eligible
    }

    fun produce(typeId: String? = productionTypeIds.firstOrNull()): ActionResult? {
        lastProductionPartialShortFunds = false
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
            // ENG-P024-007 review B-1: once at least one factory succeeded and remaining funds cannot
            // afford the next factory, stop early without submitting redundant core rejections that
            // would emit duplicate HUD warnings / UI_ERROR cues via InGameSimulationDriver.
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
            lastProductionPartialShortFunds = true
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
        lastCommandBatch = null
        if (!hasSelectedMaintainer()) return null
        val target = host.observation.units.singleOrNull {
            it.unitId == targetUnitId && maintenanceTarget(it, reclaim = true)
        }
        if (target == null) {
            host.updateFeedback(if (hasSelectedNativeMaintainer()) "Select own unit" else "Select own building", rejected = false)
            return null
        }
        return dispatch(applicable = { worker -> canMaintainTarget(worker, target, reclaim = true) }) { worker ->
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
        lastCommandBatch = null
        if (!host.actionMenu.canRepair) return null
        val target = host.observation.units.singleOrNull {
            it.unitId == targetUnitId && it.unitId !in host.selectedIds &&
                maintenanceTarget(it, reclaim = false, explicit = true)
        }
        if (target == null) {
            host.updateFeedback("Select repairable unit", rejected = false)
            return null
        }
        return dispatch(applicable = { worker -> canMaintainTarget(worker, target, reclaim = false, explicit = true) }) { worker ->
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
        lastCommandBatch = null
        if (!hasSelectedConstructor(typeId)) return null
        if (previewConstruction(
                typeId = typeId,
                order = position,
                checkQueuedSelfOverlap = checkQueuedSelfOverlap,
                replacingSelectedQueue = !append,
            )?.state == PlacementState.BLOCKED
        ) {
            host.updateFeedback("construction-unavailable", rejected = false)
            return null
        }
        val result = dispatch { worker ->
            BuildAction(
                host.nextActionId(),
                host.localPlayerId,
                worker,
                typeId,
                position,
                UUID.randomUUID().toString().replace("-", ""),
                host.world,
                append = append,
            )
        }
        if (clearSelectionOnSingle && checkNotNull(lastCommandBatch).accepted > 0) host.clearSelection()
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
        )
    }

    /** Fog-safe placement preview for global/pipette/stamp blueprint planning (independent of builder selection). */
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
        )
    }

    /** Submits one or more player-scoped blueprints into the core global blueprint pool (`ENG-P024-008`). */
    fun placeBlueprints(placements: List<BlueprintPlacementRequest>): ActionResult? {
        if (!host.isOpen || placements.isEmpty()) return null
        return host.submitAction(
            PlaceBlueprintAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                placements = placements,
                world = host.world,
            ),
        )
    }

    /** Cancels own unbuilt blueprints by IDs and/or world-space bounding rectangle (`ENG-P024-008`). */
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
            ),
        )
        val selBp = host.selectedBlueprintId
        if (selBp != null && host.observation.constructionBlueprints.none { it.blueprintId == selBp }) {
            host.clearBlueprintSelection()
        }
        return res
    }

    /** Forces one or more own eligible builders to expedite constructing an own blueprint (`ENG-P024-008`). */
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
            ),
        )
    }

    /** Rebuilds destroyed own building wrecks into regular pending blueprints (`ENG-P024-008`). */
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
            ),
        )
    }

    /**
     * Three-state `Delete` / `Backspace` semantic handler (`ENG-P024-008` / Spec §3):
     * 1. Selected own blueprint -> instant cancel (`CancelBlueprintAction`).
     * 2. Selected own under-construction building -> cancel with refund (`CancelConstructionAction`).
     * 3. Selected own completed building -> dispatch own builder to reclaim (`ReclaimUnitAction`).
     */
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
        lastUpgradePartialShortFunds = false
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
            lastUpgradePartialShortFunds = true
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

    fun move(position: Position, cohortEscort: Boolean = false, append: Boolean = false): ActionResult? {
        val selection = host.selectedIds
        val group = if (selection.size > 1) host.requestGroupMove(selection, position, cohortEscort) else null
        val res = dispatch(selection, ::canMove, group) { id ->
            MoveAction(host.nextActionId(), host.localPlayerId, id, position, host.world, cohortEscort = cohortEscort, append = append)
        }
        if (res is ActionResult.Accepted) {
            host.emitOrderRipple(position, OrderRippleKind.MOVE)
        }
        return res
    }

    val canAttackMove: Boolean
        get() = host.isOpen && host.selectedIds.any { id ->
            val unit = host.frame.unitsById[id] ?: return@any false
            canMove(unit) && hasCombatWeapon(unit)
        }

    val canGuard: Boolean
        get() = host.isOpen && host.selectedIds.any { id ->
            val unit = host.frame.unitsById[id] ?: return@any false
            canMove(unit)
        }

    val canFormationMove: Boolean
        get() {
            if (!host.isOpen || host.selectedIds.size < 2) return false
            var count = 0
            for (id in host.selectedIds) {
                val unit = host.frame.unitsById[id] ?: continue
                if (canMove(unit) && hasCombatWeapon(unit)) {
                    count++
                    if (count >= 2) return true
                }
            }
            return false
        }

    fun hasControllableSelection(): Boolean = host.isOpen && host.selectedIds.any { id ->
        val unit = host.frame.unitsById[id] ?: return@any false
        host.isControllable(unit)
    }

    fun hasMovableSelected(): Boolean = host.isOpen && host.selectedIds.any { id ->
        val unit = host.frame.unitsById[id] ?: return@any false
        canMove(unit)
    }

    fun hasArmedSelected(): Boolean = host.isOpen && host.selectedIds.any { id ->
        val unit = host.frame.unitsById[id] ?: return@any false
        host.isControllable(unit) && hasCombatWeapon(unit)
    }

    fun hasRallyCapableFactorySelected(): Boolean = selectedRallyCapableFactoryIds().isNotEmpty()

    fun canBoardOwnTransport(transport: UnitObservation): Boolean {
        if (!host.isOpen || transport.transport == null) return false
        if (transport.unitId in host.selectedIds) return false
        return host.selectedIds.any { id ->
            val u = host.frame.unitsById[id] ?: return@any false
            canMove(u) && host.scenario.unitDefinitions[u.typeId]?.building == null
        }
    }

    fun hasSelectedTransportForUnit(target: UnitObservation): Boolean {
        if (!host.isOpen || target.unitId in host.selectedIds) return false
        val targetDef = host.scenario.unitDefinitions[target.typeId] ?: return false
        if (targetDef.building != null || targetDef.movement.type == MovementType.NONE) return false
        return host.selectedIds.any { id ->
            val u = host.frame.unitsById[id] ?: return@any false
            host.isControllable(u) && u.transport != null
        }
    }

    fun canMaintainOrResumeTarget(target: UnitObservation): Boolean {
        if (!host.isOpen || target.unitId in host.selectedIds) return false
        val hp = target.health
        val maxHp = target.maxHealth
        val needsRepairOrBuild = target.constructionProgress < 1f || (hp != null && maxHp != null && hp < maxHp)
        if (!needsRepairOrBuild) return false
        if (hasSelectedMaintainer() && maintenanceTarget(target, reclaim = false)) return true
        if (target.ownerPlayerId == host.localPlayerId && target.constructionProgress < 1f &&
            hasSelectedConstructor(target.typeId)
        ) {
            return true
        }
        return false
    }

    fun selectedExpediteBuilderIds(): List<String> {
        if (!host.isOpen || host.selectedIds.isEmpty()) return emptyList()
        return host.selectedIds.sorted().filter { id ->
            val u = host.frame.unitsById[id] ?: return@filter false
            host.isControllable(u) && u.carriedBy == null && u.attachment == null &&
                u.constructionProgress >= 1f && host.scenario.unitDefinitions[u.typeId]?.builder != null
        }
    }

    private fun dispatchNonBuilderMoversAndMergeBatch(
        handledIds: Set<String>,
        primaryBatch: SelectionCommandBatch?,
        position: Position,
        cohortEscort: Boolean,
        append: Boolean,
    ) {
        val nonBuilderMovers = host.selectedIds.filterTo(LinkedHashSet()) { id ->
            id !in handledIds && host.frame.unitsById[id]?.let(::canMove) == true
        }
        if (nonBuilderMovers.isEmpty()) return
        val group = if (nonBuilderMovers.size > 1) host.requestGroupMove(nonBuilderMovers, position, cohortEscort) else null
        dispatch(nonBuilderMovers, ::canMove, group) { id ->
            MoveAction(host.nextActionId(), host.localPlayerId, id, position, host.world, cohortEscort = cohortEscort, append = append)
        }
        val moveBatch = lastCommandBatch
        if (primaryBatch != null && moveBatch != null) {
            lastCommandBatch = SelectionCommandBatch(
                members = primaryBatch.members + moveBatch.members,
                skipped = primaryBatch.skipped + moveBatch.skipped,
            )
        } else if (primaryBatch != null) {
            lastCommandBatch = primaryBatch
        }
    }

    fun commandSmartTarget(
        position: Position,
        target: UnitObservation?,
        hitBlueprintId: String?,
        append: Boolean = false,
        cohortEscort: Boolean = false,
    ): ActionResult? {
        if (target != null && target.ownerPlayerId == host.localPlayerId) {
            if (canBoardOwnTransport(target)) {
                return dispatch(
                    applicable = { u ->
                        u.unitId != target.unitId && canMove(u) && host.scenario.unitDefinitions[u.typeId]?.building == null
                    },
                ) { actor ->
                    LoadAction(host.nextActionId(), host.localPlayerId, actor, target.unitId, LoadDirection.INTO, host.world, append = append)
                }
            }
            if (hasSelectedTransportForUnit(target)) {
                return dispatch(
                    applicable = { u -> host.isControllable(u) && u.transport != null },
                ) { actor ->
                    LoadAction(host.nextActionId(), host.localPlayerId, actor, target.unitId, LoadDirection.UP, host.world, append = append)
                }
            }
        }
        if (target != null && hasSelectedMaintainer() && maintenanceTarget(target, reclaim = false)) {
            val hp = target.health
            val maxHp = target.maxHealth
            if (target.constructionProgress < 1f || (hp != null && maxHp != null && hp < maxHp)) {
                val repairWorkers = host.selectedIds.filterTo(LinkedHashSet()) { id ->
                    host.frame.unitsById[id]?.let { canMaintainTarget(it, target, reclaim = false) } == true
                }
                if (repairWorkers.isNotEmpty()) {
                    val res = dispatch(
                        selectionAtPress = repairWorkers,
                        applicable = { worker -> canMaintainTarget(worker, target, reclaim = false) },
                    ) { worker ->
                        RepairUnitAction(host.nextActionId(), host.localPlayerId, worker, target.unitId, host.world, append = append)
                    }
                    dispatchNonBuilderMoversAndMergeBatch(repairWorkers, lastCommandBatch, position, cohortEscort, append)
                    return res
                }
            }
        }
        if (target != null && target.ownerPlayerId == host.localPlayerId && target.constructionProgress < 1f &&
            hasSelectedConstructor(target.typeId)
        ) {
            val resumeWorkers = host.selectedIds.filterTo(LinkedHashSet()) { id ->
                val u = host.frame.unitsById[id] ?: return@filterTo false
                host.isControllable(u) &&
                    target.typeId in host.scenario.unitDefinitions.getValue(u.typeId).builder?.buildingTypeIds.orEmpty()
            }
            if (resumeWorkers.isNotEmpty()) {
                val res = dispatch(selectionAtPress = resumeWorkers) { worker ->
                    ResumeConstructionAction(host.nextActionId(), host.localPlayerId, worker, target.unitId, host.world, append = append)
                }
                dispatchNonBuilderMoversAndMergeBatch(resumeWorkers, lastCommandBatch, position, cohortEscort, append)
                return res
            }
        }
        if (target == null && hitBlueprintId != null && host.selectedIds.isNotEmpty()) {
            val builderIds = selectedExpediteBuilderIds()
            if (builderIds.isNotEmpty()) {
                val expRes = expediteBlueprint(hitBlueprintId, builderIds, append = append)
                dispatchNonBuilderMoversAndMergeBatch(builderIds.toSet(), null, position, cohortEscort, append)
                return expRes
            }
        }
        if (target != null && target.ownerPlayerId != host.localPlayerId) {
            return dispatch { actor ->
                AttackAction(host.nextActionId(), host.localPlayerId, actor, target.unitId, host.world, append = append)
            }
        }
        val hasMovable = hasMovableSelected()
        if (!hasMovable && target == null) {
            val rallyFactories = selectedRallyCapableFactoryIds()
            if (rallyFactories.isNotEmpty()) {
                val batchMulti = rallyFactories.size > 1 && !host.evidence.capturesObservations
                var lastAccepted: ActionResult? = null
                var lastResult: ActionResult? = null
                for (fid in rallyFactories) {
                    val res = host.submitAction(
                        UnitAction(host.nextActionId(), host.localPlayerId, fid, "setRally", host.world, cancelQueued = false, target = position),
                        deferPublish = batchMulti,
                    )
                    lastResult = res
                    if (res is ActionResult.Accepted) lastAccepted = res
                }
                if (batchMulti) host.publishFrameNow()
                if (lastAccepted != null) {
                    host.emitOrderRipple(position, OrderRippleKind.RALLY)
                }
                return lastAccepted ?: lastResult
            }
        }
        return move(position, cohortEscort = cohortEscort, append = append)
    }

    val canPatrol: Boolean
        get() = host.isOpen && host.selectedIds.any { id ->
            val unit = host.frame.unitsById[id] ?: return@any false
            canMove(unit)
        }

    val canHoldPosition: Boolean
        get() = canPatrol

    val isHoldPositionActive: Boolean
        get() = host.isOpen && host.selectedIds.any { id ->
            val unit = host.frame.unitsById[id] ?: return@any false
            canMove(unit) && unit.holdPosition
        }

    fun attackMove(
        position: Position,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = host.selectedIds,
    ): ActionResult? {
        val group = if (members.size > 1) host.requestGroupMove(members, position, cohortEscort) else null
        val res = dispatch(members, ::canMove, group) { id ->
            AttackMoveAction(host.nextActionId(), host.localPlayerId, id, position, host.world, cohortEscort = cohortEscort, append = append)
        }
        if (res is ActionResult.Accepted) {
            host.emitOrderRipple(position, OrderRippleKind.ATTACK_MOVE)
        }
        return res
    }

    fun guard(
        targetPosition: Position? = null,
        targetUnitId: String? = null,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = host.selectedIds,
    ): ActionResult? {
        val res = dispatch(members, ::canMove) { id ->
            GuardAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                unitId = id,
                target = targetPosition,
                targetUnitId = targetUnitId,
                world = host.world,
                cohortEscort = cohortEscort,
                append = append,
            )
        }
        if (res is ActionResult.Accepted) {
            val ripplePos = targetPosition ?: targetUnitId?.let { host.frame.unitsById[it]?.position }
            if (ripplePos != null) {
                host.emitOrderRipple(ripplePos, OrderRippleKind.GUARD)
            }
        }
        return res
    }

    fun patrol(
        position: Position,
        append: Boolean,
        members: Set<String> = host.selectedIds,
        cohortEscort: Boolean = false,
    ): ActionResult? = dispatch(members, ::canMove) { id ->
        PatrolAction(host.nextActionId(), host.localPlayerId, id, position, append, host.world, cohortEscort = cohortEscort)
    }

    fun stop(): ActionResult? = dispatch { id ->
        StopAction(host.nextActionId(), host.localPlayerId, id, host.world)
    }

    fun holdPosition(members: Set<String> = host.selectedIds): ActionResult? = dispatch(members, ::canMove) { id ->
        HoldPositionAction(host.nextActionId(), host.localPlayerId, id, host.world)
    }

    fun unitAction(name: String, cancelQueued: Boolean = false, target: Position? = null): ActionResult? {
        if (name == "setRally" && host.actionMenu.unitActions.any { it.name == "setRally" }) {
            val rallyFactories = selectedRallyCapableFactoryIds()
            if (rallyFactories.size > 1) {
                val batchMulti = !host.evidence.capturesObservations
                var lastAccepted: ActionResult? = null
                var lastResult: ActionResult? = null
                for (fid in rallyFactories) {
                    val res = host.submitAction(
                        UnitAction(host.nextActionId(), host.localPlayerId, fid, name, host.world, cancelQueued, target = target),
                        deferPublish = batchMulti,
                    )
                    lastResult = res
                    if (res is ActionResult.Accepted) lastAccepted = res
                }
                if (batchMulti) host.publishFrameNow()
                if (lastAccepted != null && target != null) {
                    host.emitOrderRipple(target, OrderRippleKind.RALLY)
                }
                return lastAccepted ?: lastResult
            }
        }
        return host.actionMenu.unitActions.singleOrNull { it.name == name }?.let {
            val member = if (name == "launchNuke") nuclearLaunchMember(host.observation, host.selectedIds, cancelQueued)?.unitId
            else host.selectedId
            member?.let { id ->
                val res = host.submitAction(UnitAction(host.nextActionId(), host.localPlayerId, id, name, host.world, cancelQueued, target = target))
                if (name == "setRally" && res is ActionResult.Accepted && target != null) {
                    host.emitOrderRipple(target, OrderRippleKind.RALLY)
                }
                res
            }
        }
    }

    fun previewGroundAction(name: String, target: Position): GroundActionPreview? {
        val obs = host.observation
        val map = host.scenario.map
        if (name == "transport-unload-target") {
            if (!canTargetUnload()) return null
            val selected = obs.units.singleOrNull { it.unitId == host.selectedId } ?: return null
            val inBounds = target.x.isFinite() && target.y.isFinite() &&
                target.x in 0.0..(map.widthTiles.toDouble() * map.tileWidth) &&
                target.y in 0.0..(map.heightTiles.toDouble() * map.tileHeight)
            return GroundActionPreview(selected.position, target, inBounds, 0.0, 0.0, 0.0)
        }
        if (!host.isOpen || host.actionMenu.unitActions.none { it.name == name && it.available && it.groundTargeted }) return null
        val selected = if (name == "launchNuke") nuclearLaunchMember(obs, host.selectedIds)
        else obs.units.singleOrNull { it.unitId == host.selectedId }
        val definition = selected?.let { host.scenario.unitDefinitions.getValue(it.typeId) }
        val source = if (name == "blink" && selected?.attachmentOverview != null) {
            val overview = checkNotNull(selected.attachmentOverview)
            val slot = overview.slots.singleOrNull { it.number == overview.selectedSlot } ?: return null
            obs.units.singleOrNull { it.unitId == slot.unitId } ?: return null
        } else selected ?: return null
        val origin = source.position
        if (name == "setRally") {
            return GroundActionPreview(
                origin,
                target,
                target.x.isFinite() && target.y.isFinite() &&
                    target.x in 0.0..(map.widthTiles.toDouble() * map.tileWidth) &&
                    target.y in 0.0..(map.heightTiles.toDouble() * map.tileHeight),
                0.0,
                0.0,
                0.0,
            )
        }
        val x = target.x.toFloat() - origin.x.toFloat()
        val y = target.y.toFloat() - origin.y.toFloat()
        val squared = x * x + y * y
        if (name == "launchNuke") {
            return GroundActionPreview(origin, target, squared.isFinite() && squared >= 260f * 260f && squared <= 9999f * 9999f)
        }
        val blink = name == "blink"
        val sourceDefinition = host.scenario.unitDefinitions.getValue(source.typeId)
        val launchProfile = if (blink) null else definition?.customActions?.actions?.singleOrNull { it.name == name }?.groundLaunch
        val range = if (blink) (sourceDefinition.attachmentModule?.parentBlink ?: sourceDefinition.blink)?.range
        else launchProfile?.range
        if (range == null) return null
        val (column, row) = if (blink) BlinkTarget.cell(target, map)
        else floor(target.x / map.tileWidth).toInt() to floor(target.y / map.tileHeight).toInt()
        val finite = target.x.toFloat().isFinite() && target.y.toFloat().isFinite() && squared.isFinite()
        val inRange = finite && squared <= range * range
        val inBounds = column in 0 until map.widthTiles && row in 0 until map.heightTiles
        // ADR-015: Never consult authoritative static terrain on unexplored cells (`!cell.known`).
        val knownCellBlocked = if (!inBounds) {
            true
        } else {
            val cellIndex = row * map.widthTiles + column
            if (!host.frame.isCellKnownAt(cellIndex)) {
                false
            } else if (blink) {
                map.hoverBlocking.isBlocked(column, row)
            } else {
                when (launchProfile?.movementType) {
                    MovementType.OVER_CLIFF -> map.overCliffBlocking.isBlocked(column, row)
                    MovementType.OVER_CLIFF_WATER -> map.overCliffWaterBlocking.isBlocked(column, row)
                    MovementType.WATER -> map.waterBlocking.isBlocked(column, row)
                    MovementType.HOVER, null -> map.hoverBlocking.isBlocked(column, row)
                    MovementType.AIR, MovementType.NONE -> false
                    MovementType.LAND -> map.blocking.isBlocked(column, row)
                }
            }
        }
        val openGround = finite && inRange && inBounds && !knownCellBlocked
        val occupied = openGround && obs.units.any { unit ->
            unit.alive && host.scenario.unitDefinitions.getValue(unit.typeId).building?.let { building ->
                (column to row) in ConstructionPlacement.footprint(
                    map.widthTiles,
                    map.heightTiles,
                    map.tileWidth,
                    map.tileHeight,
                    unit.position,
                    building.footprint,
                    building.anchor,
                ).cells
            } == true
        }
        val valid = openGround && !occupied
        val rejectionCode = when {
            valid || !blink -> null
            !finite -> "invalid-action-target"
            !inRange -> "action-target-out-of-range"
            else -> "action-target-impassable"
        }
        return GroundActionPreview(origin, target, valid, 0.0, range, 0.0, rejectionCode)
    }

    fun submarineDepth(surface: Boolean): ActionResult? =
        host.actionMenu.depthAction?.takeIf { it.surface == surface }?.let {
            host.submitAction(SubmarineDepthAction(host.nextActionId(), host.localPlayerId, checkNotNull(host.selectedId), surface, host.world))
        }

    fun amphibiousFlight(flying: Boolean): ActionResult? =
        host.actionMenu.flightAction?.takeIf { it.flying == flying && it.available }?.let {
            host.submitAction(AmphibiousFlightAction(host.nextActionId(), host.localPlayerId, checkNotNull(host.selectedId), flying, host.world))
        }

    fun unload(unloading: Boolean): ActionResult? {
        val unitId = host.selectedId ?: return null
        if (!unloading && pendingUnloadTargets.remove(unitId) != null) {
            return host.submitAction(StopAction(host.nextActionId(), host.localPlayerId, unitId, host.world))
        }
        return host.actionMenu.transportAction?.takeIf { it.available && it.unloading == unloading }?.let {
            pendingUnloadTargets.remove(unitId)
            host.submitAction(UnloadAction(host.nextActionId(), host.localPlayerId, unitId, unloading, host.world))
        }
    }

    fun unloadAt(position: Position, append: Boolean = false): ActionResult? {
        if (!canTargetUnload()) return null
        val unitId = host.selectedId ?: return null
        val unit = host.observation.units.firstOrNull { it.unitId == unitId && it.alive } ?: return null
        val tr = unit.transport ?: return null
        if (append && unit.tasks.isNotEmpty()) {
            return host.submitAction(UnloadAction(host.nextActionId(), host.localPlayerId, unitId, true, host.world, target = position, append = true))
        }
        val dist = hypot(position.x - unit.position.x, position.y - unit.position.y)
        if (dist <= 24.0 && tr.canUnload) {
            pendingUnloadTargets.remove(unitId)
            return host.submitAction(UnloadAction(host.nextActionId(), host.localPlayerId, unitId, true, host.world))
        }
        pendingUnloadTargets.remove(unitId)
        val moveRes = host.submitAction(MoveAction(host.nextActionId(), host.localPlayerId, unitId, position, host.world))
        if (moveRes is ActionResult.Accepted) {
            pendingUnloadTargets[unitId] = position
        }
        return moveRes
    }

    fun command(position: Position, append: Boolean = false, cohortEscort: Boolean = false): ActionResult? {
        val obs = host.observation
        val targetId = host.unitAt(position)
        val target = obs.units.firstOrNull { it.unitId == targetId }
        if (target != null && target.ownerPlayerId == host.localPlayerId) {
            if (target.transport != null && host.selectedIds.any { it != target.unitId }) {
                return dispatch { actor ->
                    LoadAction(host.nextActionId(), host.localPlayerId, actor, target.unitId, LoadDirection.INTO, host.world, append = append)
                }
            }
            if (obs.units.any { it.unitId in host.selectedIds && host.isControllable(it) && it.transport != null }) {
                return dispatch { actor ->
                    LoadAction(host.nextActionId(), host.localPlayerId, actor, target.unitId, LoadDirection.UP, host.world, append = append)
                }
            }
        }
        if (hasSelectedMaintainer() && target != null && maintenanceTarget(target, reclaim = false) &&
            (target.constructionProgress < 1f || target.health!! < target.maxHealth!!)
        ) {
            return dispatch(applicable = { worker -> canMaintainTarget(worker, target, reclaim = false) }) { worker ->
                RepairUnitAction(host.nextActionId(), host.localPlayerId, worker, target.unitId, host.world, append = append)
            }
        }
        if (target != null && target.ownerPlayerId == host.localPlayerId && target.constructionProgress < 1f &&
            hasSelectedConstructor(target.typeId)
        ) {
            return dispatch { worker ->
                ResumeConstructionAction(host.nextActionId(), host.localPlayerId, worker, target.unitId, host.world, append = append)
            }
        }
        // ENG-P024-008: Plain right-click on an own pending blueprint with selected builder(s) -> ExpediteBlueprintAction.
        if (target == null && host.selectedIds.isNotEmpty()) {
            val hitBp = BlueprintPlanningModel.blueprintAt(obs, host.scenario.unitDefinitions, position)
            if (hitBp != null) {
                val builderIds = host.selectedIds.sorted().filter { id ->
                    val u = host.frame.unitsById[id] ?: return@filter false
                    host.isControllable(u) && u.carriedBy == null && u.attachment == null &&
                        u.constructionProgress >= 1f && host.scenario.unitDefinitions[u.typeId]?.builder != null
                }
                if (builderIds.isNotEmpty()) {
                    val expRes = expediteBlueprint(hitBp.blueprintId, builderIds, append = append)
                    val nonBuilderMovers = host.selectedIds.filterTo(LinkedHashSet()) { id ->
                        id !in builderIds && host.frame.unitsById[id]?.let(::canMove) == true
                    }
                    if (nonBuilderMovers.isNotEmpty()) {
                        val group = if (nonBuilderMovers.size > 1) host.requestGroupMove(nonBuilderMovers, position, cohortEscort) else null
                        dispatch(nonBuilderMovers, ::canMove, group) { id ->
                            MoveAction(host.nextActionId(), host.localPlayerId, id, position, host.world, cohortEscort = cohortEscort, append = append)
                        }
                    }
                    return expRes
                }
            }
        }
        return if (target != null && target.ownerPlayerId != host.localPlayerId) {
            dispatch { actor ->
                AttackAction(host.nextActionId(), host.localPlayerId, actor, target.unitId, host.world, append = append)
            }
        } else {
            val hasMovable = host.selectedIds.any { id -> host.frame.unitsById[id]?.let(::canMove) == true }
            if (!hasMovable && target == null) {
                val rallyFactories = selectedRallyCapableFactoryIds()
                if (rallyFactories.isNotEmpty()) {
                    val batchMulti = rallyFactories.size > 1 && !host.evidence.capturesObservations
                    var lastAccepted: ActionResult? = null
                    var lastResult: ActionResult? = null
                    for (fid in rallyFactories) {
                        val res = host.submitAction(
                            UnitAction(host.nextActionId(), host.localPlayerId, fid, "setRally", host.world, cancelQueued = false, target = position),
                            deferPublish = batchMulti,
                        )
                        lastResult = res
                        if (res is ActionResult.Accepted) lastAccepted = res
                    }
                    if (batchMulti) host.publishFrameNow()
                    if (lastAccepted != null) {
                        host.emitOrderRipple(position, OrderRippleKind.RALLY)
                    }
                    return lastAccepted ?: lastResult
                }
            }
            move(position, cohortEscort = cohortEscort, append = append)
        }
    }

    fun processPendingUnloadsAfterPublish() {
        if (pendingUnloadTargets.isEmpty()) return
        val curUnitsById = host.frame.unitsById
        val iter = pendingUnloadTargets.entries.iterator()
        while (iter.hasNext()) {
            val (uid, dest) = iter.next()
            val unit = curUnitsById[uid]?.takeIf { it.alive }
            val tr = unit?.transport
            if (unit == null || tr == null || tr.passengerCount == 0 || tr.unloading) {
                iter.remove()
                continue
            }
            val dist = hypot(dest.x - unit.position.x, dest.y - unit.position.y)
            if (dist <= 32.0) {
                iter.remove()
                if (tr.canUnload) {
                    host.submitAction(UnloadAction(host.nextActionId(), host.localPlayerId, uid, true, host.world))
                }
            } else if (unit.moveTarget == null) {
                iter.remove()
            }
        }
    }

    fun recordImmobileRejections(results: List<ActionResult>) {
        if (results.isEmpty()) return
        for (result in results) {
            if (result is ActionResult.Rejected && result.error.code == "immobile-unit") {
                val member = lastCommandBatch?.members?.firstOrNull { it.result.actionId == result.actionId } ?: continue
                immobileMoveMembers += member.unitId
                host.updateFeedback(result.error.code, rejected = true)
            }
        }
    }

    fun clear() {
        pendingUnloadTargets.clear()
        immobileMoveMembers.clear()
    }

    private fun dispatch(
        selectionAtPress: Set<String> = host.selectedIds,
        applicable: (UnitObservation) -> Boolean = host::isControllable,
        moveGroup: GroupMoveRequest? = null,
        action: (String) -> Action,
    ): ActionResult? {
        val members = selectionAtPress.sorted()
        val revision = host.selectionRevision
        val results = mutableListOf<SelectionCommandMember>()
        var skipped = 0
        arrivalCommandStep = host.nextStep
        immobileMoveMembers.clear()
        lastCommandBatch = null
        val batchMulti = members.size > 1 && !host.evidence.capturesObservations
        for (id in members) {
            if (members.size > 1 && host.observation.units.none { it.unitId == id && applicable(it) }) {
                skipped++
                continue
            }
            pendingUnloadTargets.remove(id)
            results += SelectionCommandMember(id, host.submitAction(action(id), moveGroup, deferPublish = batchMulti))
        }
        if (batchMulti && results.isNotEmpty()) {
            host.publishFrameNow()
        }
        val batch = SelectionCommandBatch(results, skipped)
        lastCommandBatch = batch
        if (members.isEmpty()) {
            host.updateFeedback("No selection", rejected = false)
        } else if (members.size > 1) {
            val summary = (if (batch.withoutDestination > 0) {
                "Accepted ${batch.dispatched}, no destination ${batch.withoutDestination}, rejected ${batch.rejected}, skipped ${batch.skipped}"
            } else if (batch.queueFull == members.size) {
                "construction-queue-full"
            } else if (batch.queueFull > 0) {
                "Added ${batch.added}, queue full ${batch.queueFull}, rejected ${batch.rejected}, skipped ${batch.skipped}"
            } else {
                "Accepted ${batch.accepted}, rejected ${batch.rejected}, skipped ${batch.skipped}"
            }) + results.mapNotNull { (it.result as? ActionResult.Rejected)?.error?.code }
                .distinct().joinToString(", ", prefix = "; ")
            host.updateFeedback(summary, rejected = batch.rejected > 0)
        }
        host.evidence.record("selection-command") {
            mapOf(
                "accepted" to batch.accepted,
                "added" to batch.added,
                "queueFull" to batch.queueFull,
                "rejected" to batch.rejected,
                "skipped" to batch.skipped,
                "withoutDestination" to batch.withoutDestination,
                "selectionRevision" to revision,
                "selectionAtPress" to members,
                "members" to results.map { mapOf("unitId" to it.unitId, "result" to it.result.fields()) },
            )
        }
        return results.lastOrNull()?.result
    }

    private fun hasSelectedConstructor(typeId: String): Boolean = host.isOpen &&
        (host.scenario.nukesEnabled || host.scenario.unitDefinitions[typeId]?.nuclearSilo == null) &&
        host.observation.units.any { unit ->
            unit.unitId in host.selectedIds && host.isControllable(unit) &&
                typeId in host.scenario.unitDefinitions.getValue(unit.typeId).builder?.buildingTypeIds.orEmpty()
        }

    private fun hasSelectedNativeMaintainer(): Boolean = host.isOpen && host.observation.units.any { unit ->
        unit.unitId in host.selectedIds && host.isControllable(unit) &&
            host.scenario.unitDefinitions.getValue(unit.typeId).maintenance != null
    }

    private fun maintenanceTarget(target: UnitObservation, reclaim: Boolean, explicit: Boolean = false): Boolean =
        host.observation.units.any { it.unitId in host.selectedIds && canMaintainTarget(it, target, reclaim, explicit) }

    private fun canMaintainTarget(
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

    private fun canMove(unit: UnitObservation): Boolean = host.isControllable(unit) && unit.carriedBy == null &&
        host.scenario.unitDefinitions.getValue(unit.typeId).movement.type != MovementType.NONE

    private fun hasCombatWeapon(unit: UnitObservation): Boolean {
        val def = host.scenario.unitDefinitions.getValue(unit.typeId)
        if (def.combat != null) return true
        val slots = unit.attachmentOverview?.slots ?: return false
        return slots.any { slot -> host.scenario.unitDefinitions[slot.typeId]?.combat != null }
    }
}

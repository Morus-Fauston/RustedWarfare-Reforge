package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.sim.Action
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AmphibiousFlightAction
import com.rustedwarfare.reforge.core.sim.AttackAction
import com.rustedwarfare.reforge.core.sim.AttackMoveAction
import com.rustedwarfare.reforge.core.sim.BlinkTarget
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.ConstructionPlacement
import com.rustedwarfare.reforge.core.sim.GuardAction
import com.rustedwarfare.reforge.core.sim.HoldPositionAction
import com.rustedwarfare.reforge.core.sim.LoadAction
import com.rustedwarfare.reforge.core.sim.LoadDirection
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MoveArrival
import com.rustedwarfare.reforge.core.sim.PatrolAction
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RepairUnitAction
import com.rustedwarfare.reforge.core.sim.ResumeConstructionAction
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.StopAction
import com.rustedwarfare.reforge.core.sim.SubmarineDepthAction
import com.rustedwarfare.reforge.core.sim.UnitAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnloadAction
import com.rustedwarfare.reforge.core.sim.WorldHandle
import java.util.Locale
import kotlin.math.floor
import kotlin.math.hypot
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.overlay.*

/**
 * Narrow internal host seam allowing [MatchOrderDispatcher] to issue all tactical, production,
 * construction, maintenance, upgrade, transport, and special unit commands cleanly.
 */
internal interface OrderDispatcherHost {
    val isOpen: Boolean
    val localPlayerId: String
    val scenario: Scenario
    val activeWorldId: String get() = scenario.defaultWorldId
    val activeMap: MapDefinition get() = scenario.mapForWorld(activeWorldId)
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
    fun requestFormationGroupMove(slotsByUnit: Map<String, Position>, midpoint: Position, cohortEscort: Boolean): GroupMoveRequest? = null
    fun submitAction(action: Action, moveGroup: GroupMoveRequest? = null, deferPublish: Boolean = false): ActionResult
    fun publishFrameNow()
    fun updateFeedback(message: String, rejected: Boolean = false)
    fun emitOrderRipple(position: Position, kind: OrderRippleKind) {}
}

/**
 * Deep module owning gameplay order dispatch, batch execution, construction/ground-action
 * previewing, pending transport unload tracking, and player-facing feedback formatting.
 */
internal class MatchOrderDispatcher(
    private val host: OrderDispatcherHost,
) {
    private val productionAndConstruction = MatchProductionAndConstructionDispatcher(host, this)
    internal val cohortDispatcher = MatchCohortDispatcher(host, this)

    var lastCommandBatch: SelectionCommandBatch? = null
        internal set

    var lastProductionPartialShortFunds: Boolean = false
        internal set

    var lastUpgradePartialShortFunds: Boolean = false
        internal set

    private var arrivalCommandStep = 0L
    private val pendingUnloadTargets = LinkedHashMap<String, Position>()
    private val immobileMoveMembers = mutableSetOf<String>()

    fun queuedUnloads(): Map<String, Position> = LinkedHashMap(pendingUnloadTargets)

    fun restoreUnloads(orders: Map<String, Position>) {
        check(pendingUnloadTargets.isEmpty())
        pendingUnloadTargets.putAll(orders)
    }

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

    fun produce(typeId: String? = productionTypeIds.firstOrNull()): ActionResult? =
        productionAndConstruction.produce(typeId)

    fun cancelProduction(
        typeId: String? = productionTypeIds.firstOrNull(),
        singleFactoryOnly: Boolean = false,
    ): ActionResult? = productionAndConstruction.cancelProduction(typeId, singleFactoryOnly)

    fun reclaimTargetAt(position: Position): String? = productionAndConstruction.reclaimTargetAt(position)

    fun reclaim(position: Position, append: Boolean = false): ActionResult? =
        productionAndConstruction.reclaim(position, append)

    fun reclaim(targetUnitId: String, append: Boolean = false): ActionResult? =
        productionAndConstruction.reclaim(targetUnitId, append)

    fun repairTargetAt(position: Position): String? = productionAndConstruction.repairTargetAt(position)

    fun repair(targetUnitId: String, append: Boolean = false): ActionResult? =
        productionAndConstruction.repair(targetUnitId, append)

    fun build(
        typeId: String,
        position: Position,
        append: Boolean = false,
        checkQueuedSelfOverlap: Boolean = false,
        clearSelectionOnSingle: Boolean = !append,
    ): ActionResult? = productionAndConstruction.build(
        typeId, position, append, checkQueuedSelfOverlap, clearSelectionOnSingle,
    )

    fun hasSelectedMaintainer(): Boolean = productionAndConstruction.hasSelectedMaintainer()

    fun previewConstruction(
        typeId: String,
        order: Position,
        checkQueuedSelfOverlap: Boolean = true,
        replacingSelectedQueue: Boolean = false,
    ): ConstructionPreview? = productionAndConstruction.previewConstruction(
        typeId, order, checkQueuedSelfOverlap, replacingSelectedQueue,
    )

    /** Fog-safe placement preview for global/pipette/stamp blueprint planning (independent of builder selection). */
    fun previewBlueprint(
        typeId: String,
        order: Position,
        checkQueuedSelfOverlap: Boolean = true,
    ): ConstructionPreview? = productionAndConstruction.previewBlueprint(typeId, order, checkQueuedSelfOverlap)

    /** Submits one or more player-scoped blueprints into the core global blueprint pool. */
    fun placeBlueprints(placements: List<BlueprintPlacementRequest>): ActionResult? =
        productionAndConstruction.placeBlueprints(placements)

    /** Cancels own unbuilt blueprints by IDs and/or world-space bounding rectangle. */
    fun cancelBlueprints(
        blueprintIds: Set<String> = emptySet(),
        areaMin: Position? = null,
        areaMax: Position? = null,
    ): ActionResult? = productionAndConstruction.cancelBlueprints(blueprintIds, areaMin, areaMax)

    /** Forces one or more own eligible builders to expedite constructing an own blueprint. */
    fun expediteBlueprint(
        blueprintId: String,
        builderUnitIds: List<String>,
        append: Boolean = false,
    ): ActionResult? = productionAndConstruction.expediteBlueprint(blueprintId, builderUnitIds, append)

    /** Rebuilds destroyed own building records into regular pending blueprints. */
    fun rebuildDestroyed(
        recordIds: Set<String> = emptySet(),
        areaMin: Position? = null,
        areaMax: Position? = null,
        forceBaseTier: Boolean = false,
    ): ActionResult? = productionAndConstruction.rebuildDestroyed(recordIds, areaMin, areaMax, forceBaseTier)

    fun eraseDestroyedRecords(
        recordIds: Set<String> = emptySet(),
        areaMin: Position? = null,
        areaMax: Position? = null,
    ): ActionResult? = productionAndConstruction.eraseDestroyedRecords(recordIds, areaMin, areaMax)

    /**
     * Three-state `Delete` semantic handler:
     * 1. Selected own blueprint -> instant cancel.
     * 2. Selected own under-construction building -> cancel with refund.
     * 3. Selected own completed building -> dispatch own builder to reclaim.
     */
    fun deleteSelected(): ActionResult? = productionAndConstruction.deleteSelected()

    fun upgrade(actionKey: String): ActionResult? = productionAndConstruction.upgrade(actionKey)

    fun cancelUpgrade(actionKey: String, singleUnitOnly: Boolean = false): ActionResult? =
        productionAndConstruction.cancelUpgrade(actionKey, singleUnitOnly)

    fun canCancelConstruction(): Boolean = productionAndConstruction.canCancelConstruction()

    fun cancelConstruction(): ActionResult? = productionAndConstruction.cancelConstruction()

    fun move(position: Position, cohortEscort: Boolean = false, append: Boolean = false): ActionResult? {
        val selection = host.selectedIds
        val group = if (selection.size > 1) host.requestGroupMove(selection, position, cohortEscort) else null
        val res = dispatch(selection, ::canMove, group) { id ->
            MoveAction(host.nextActionId(), host.localPlayerId, id, position, host.world, cohortEscort = cohortEscort, append = append, worldId = host.activeWorldId)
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

    val canFormationMove: Boolean get() = cohortDispatcher.canFormationMove

    val canCohortCommand: Boolean get() = cohortDispatcher.canCohortCommand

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

    fun canBoardOwnTransport(transport: UnitObservation): Boolean =
        cohortDispatcher.canBoardOwnTransport(transport)

    fun hasSelectedTransportForUnit(target: UnitObservation): Boolean =
        cohortDispatcher.hasSelectedTransportForUnit(target)

    fun canMaintainOrResumeTarget(target: UnitObservation): Boolean {
        if (!host.isOpen || target.unitId in host.selectedIds) return false
        val hp = target.health
        val maxHp = target.maxHealth
        val needsRepairOrBuild = target.constructionProgress < 1f || (hp != null && maxHp != null && hp < maxHp)
        if (!needsRepairOrBuild) return false
        if (hasSelectedMaintainer() && productionAndConstruction.maintenanceTarget(target, reclaim = false)) return true
        if (target.ownerPlayerId == host.localPlayerId && target.constructionProgress < 1f &&
            productionAndConstruction.hasSelectedConstructor(target.typeId)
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
            MoveAction(host.nextActionId(), host.localPlayerId, id, position, host.world, cohortEscort = cohortEscort, append = append, worldId = host.activeWorldId)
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
        if (target != null && hasSelectedMaintainer() && productionAndConstruction.maintenanceTarget(target, reclaim = false)) {
            val hp = target.health
            val maxHp = target.maxHealth
            if (target.constructionProgress < 1f || (hp != null && maxHp != null && hp < maxHp)) {
                val repairWorkers = host.selectedIds.filterTo(LinkedHashSet()) { id ->
                    host.frame.unitsById[id]?.let { productionAndConstruction.canMaintainTarget(it, target, reclaim = false) } == true
                }
                if (repairWorkers.isNotEmpty()) {
                    val res = dispatch(
                        selectionAtPress = repairWorkers,
                        applicable = { worker -> productionAndConstruction.canMaintainTarget(worker, target, reclaim = false) },
                    ) { worker ->
                        RepairUnitAction(host.nextActionId(), host.localPlayerId, worker, target.unitId, host.world, append = append)
                    }
                    dispatchNonBuilderMoversAndMergeBatch(repairWorkers, lastCommandBatch, position, cohortEscort, append)
                    return res
                }
            }
        }
        if (target != null && target.ownerPlayerId == host.localPlayerId && target.constructionProgress < 1f &&
            productionAndConstruction.hasSelectedConstructor(target.typeId)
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
                        UnitAction(host.nextActionId(), host.localPlayerId, fid, "setRally", host.world, cancelQueued = false, target = position, worldId = host.activeWorldId),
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
            AttackMoveAction(host.nextActionId(), host.localPlayerId, id, position, host.world, cohortEscort = cohortEscort, append = append, worldId = host.activeWorldId)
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
                worldId = host.activeWorldId,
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
    ): ActionResult? = cohortDispatcher.patrol(position, append, members, cohortEscort)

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
                        UnitAction(host.nextActionId(), host.localPlayerId, fid, name, host.world, cancelQueued, target = target, worldId = host.activeWorldId),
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
                val res = host.submitAction(UnitAction(host.nextActionId(), host.localPlayerId, id, name, host.world, cancelQueued, target = target, worldId = host.activeWorldId))
                if (name == "setRally" && res is ActionResult.Accepted && target != null) {
                    host.emitOrderRipple(target, OrderRippleKind.RALLY)
                }
                res
            }
        }
    }

    fun previewGroundAction(name: String, target: Position): GroundActionPreview? {
        val obs = host.observation
        val map = host.activeMap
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
        val mod = source.unitActions?.actions?.firstOrNull { it.name == name && it.modAction }
        if (mod != null) {
            val col = floor(target.x / map.tileWidth).toInt()
            val row = floor(target.y / map.tileHeight).toInt()
            val type = mod.terrain
            val valid = target.x.isFinite() && target.y.isFinite() && col in 0 until map.widthTiles &&
                row in 0 until map.heightTiles && (type == null || type == MovementType.AIR ||
                !host.frame.isCellKnownAt(row * map.widthTiles + col) || !map.blockingFor(type).isBlocked(col, row))
            return GroundActionPreview(origin, target, valid, 0.0, 0.0, 0.0)
        }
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
        // Never consult authoritative static terrain on unexplored cells.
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
            host.submitAction(UnloadAction(host.nextActionId(), host.localPlayerId, unitId, unloading, host.world, worldId = host.activeWorldId))
        }
    }

    fun unloadAt(position: Position, append: Boolean = false): ActionResult? {
        if (!canTargetUnload()) return null
        val unitId = host.selectedId ?: return null
        val unit = host.observation.units.firstOrNull { it.unitId == unitId && it.alive } ?: return null
        val tr = unit.transport ?: return null
        if (append && unit.tasks.isNotEmpty()) {
            return host.submitAction(UnloadAction(host.nextActionId(), host.localPlayerId, unitId, true, host.world, target = position, append = true, worldId = host.activeWorldId))
        }
        val dist = hypot(position.x - unit.position.x, position.y - unit.position.y)
        if (dist <= 24.0 && tr.canUnload) {
            pendingUnloadTargets.remove(unitId)
            return host.submitAction(UnloadAction(host.nextActionId(), host.localPlayerId, unitId, true, host.world, worldId = host.activeWorldId))
        }
        pendingUnloadTargets.remove(unitId)
        val moveRes = host.submitAction(MoveAction(host.nextActionId(), host.localPlayerId, unitId, position, host.world, worldId = host.activeWorldId))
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
        if (hasSelectedMaintainer() && target != null && productionAndConstruction.maintenanceTarget(target, reclaim = false) &&
            (target.constructionProgress < 1f || target.health!! < target.maxHealth!!)
        ) {
            return dispatch(applicable = { worker -> productionAndConstruction.canMaintainTarget(worker, target, reclaim = false) }) { worker ->
                RepairUnitAction(host.nextActionId(), host.localPlayerId, worker, target.unitId, host.world, append = append)
            }
        }
        if (target != null && target.ownerPlayerId == host.localPlayerId && target.constructionProgress < 1f &&
            productionAndConstruction.hasSelectedConstructor(target.typeId)
        ) {
            return dispatch { worker ->
                ResumeConstructionAction(host.nextActionId(), host.localPlayerId, worker, target.unitId, host.world, append = append)
            }
        }
        // Plain right-click on an own pending blueprint with selected builder(s) -> ExpediteBlueprintAction.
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
                            MoveAction(host.nextActionId(), host.localPlayerId, id, position, host.world, cohortEscort = cohortEscort, append = append, worldId = host.activeWorldId)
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
                            UnitAction(host.nextActionId(), host.localPlayerId, fid, "setRally", host.world, cancelQueued = false, target = position, worldId = host.activeWorldId),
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
                    host.submitAction(UnloadAction(host.nextActionId(), host.localPlayerId, uid, true, host.world, worldId = host.activeWorldId))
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

    internal fun clearLastCommandBatch() {
        lastCommandBatch = null
    }

    internal fun dispatch(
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

    internal fun canMove(unit: UnitObservation): Boolean = host.isControllable(unit) && unit.carriedBy == null &&
        host.scenario.unitDefinitions.getValue(unit.typeId).movement.type != MovementType.NONE

    internal fun hasCombatWeapon(unit: UnitObservation): Boolean {
        val def = host.scenario.unitDefinitions.getValue(unit.typeId)
        if (def.combat != null) return true
        val slots = unit.attachmentOverview?.slots ?: return false
        return slots.any { slot -> host.scenario.unitDefinitions[slot.typeId]?.combat != null }
    }
}

package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.overlay.*

internal data class ProductionActionView(
    val typeId: String,
    val title: String,
    val imagePath: Path,
    val totalFrames: Int,
    val price: Long,
    val rate: Float,
    val maximumHealth: Double?,
    val moveSpeed: Double,
    val count: Int,
    val progress: Float?,
    val affordable: Boolean,
    val durationSeconds: Double? = null,
    val shieldMax: Float? = null,
    val shieldDirectional: Boolean = false,
    val energyMax: Float? = null,
    val attackRange: Double? = null,
    val dps: Double? = null,
    val gate: com.rustedwarfare.reforge.core.sim.BuildGate? = null,
) {
    private var tooltipBuilder: (() -> String)? = null
    private var cachedTooltip: String? = null

    internal fun withLazyTooltip(builder: () -> String): ProductionActionView = apply {
        tooltipBuilder = builder
        cachedTooltip = null
    }

    val tooltip: String
        get() = cachedTooltip ?: (tooltipBuilder?.invoke() ?: "").also { cachedTooltip = it }
}

internal data class ProductionNotice(val text: String, val step: Long)

data class ConstructionActionView internal constructor(
    val typeId: String,
    val title: String,
    val imagePath: Path,
    val price: Long,
    val maximumHealth: Double,
    val rate: Float,
    val panelTitle: String = title,
    val durationSeconds: Double? = null,
    val nominalIncome: Float? = null,
    val shieldMax: Float? = null,
    val shieldDirectional: Boolean = false,
    val energyMax: Float? = null,
    val attackRange: Double? = null,
    val dps: Double? = null,
    val gate: com.rustedwarfare.reforge.core.sim.BuildGate? = null,
) {
    private var tooltipBuilder: (() -> String)? = null
    private var cachedTooltip: String? = null

    internal fun withLazyTooltip(builder: () -> String): ConstructionActionView = apply {
        tooltipBuilder = builder
        cachedTooltip = null
    }

    val tooltip: String
        get() = cachedTooltip ?: (tooltipBuilder?.invoke() ?: "").also { cachedTooltip = it }
}

internal enum class PlacementState { CLEAR, BLOCKED, UNEXPLORED }

internal data class ConstructionPreview(
    val typeId: String,
    val position: Position,
    val state: PlacementState,
    val cells: List<Pair<Int, Int>>,
    val message: String? = null,
)

internal data class GroundActionPreview(
    val source: Position,
    val position: Position,
    val valid: Boolean,
    val minimumRange: Double = 260.0,
    val maximumRange: Double = 9999.0,
    val areaRadius: Double = 250.0,
    val rejection: String? = null,
)

internal data class SelectionCommandMember(val unitId: String, val result: ActionResult)

internal class SelectionCommandBatch(members: List<SelectionCommandMember>, val skipped: Int) {
    val members: List<SelectionCommandMember> = java.util.Collections.unmodifiableList(ArrayList(members))
    val accepted: Int get() = members.count { it.result is ActionResult.Accepted }
    val rejected: Int get() = members.count { it.result is ActionResult.Rejected }
    val withoutDestination: Int get() = members.count { member ->
        (member.result as? ActionResult.Accepted)?.events?.any { it.kind == "group-destination-unavailable" } == true
    }
    val dispatched: Int get() = accepted - withoutDestination
    val queueFull: Int get() = members.count { member ->
        (member.result as? ActionResult.Accepted)?.events?.any { it.kind == "construction-queue-full" } == true
    }
    val added: Int get() = accepted - queueFull
}

/**
 * Stateless inspection, task-target resolution, smart touch tap dispatch, and action evidence
 * serialization helpers extracted from [SandboxSession].
 */
internal object SessionInspectionAndBlueprintFacade {
    fun queuedBuildGhostViews(session: SandboxSession): List<QueuedBuildGhostView> {
        if (!session.isOpen) return emptyList()
        val out = ArrayList<QueuedBuildGhostView>()
        val defs = session.scenario.unitDefinitions
        for (u in session.observation.units) {
            if (!u.alive || u.ownerPlayerId != session.localPlayerId) continue
            var qIdx = 0
            for (task in u.tasks) {
                if (task.kind != UnitTaskKind.BUILD) continue
                val bType = task.buildingTypeId ?: continue
                val pos = task.snappedBuildPosition(defs) ?: task.target ?: continue
                out += QueuedBuildGhostView(
                    builderUnitId = u.unitId,
                    builderPosition = u.position,
                    queueIndex = qIdx++,
                    buildingTypeId = bType,
                    position = pos,
                    displayRadius = session.displayRadiusForView(bType),
                    blueprintId = task.blueprintId,
                )
            }
        }
        return out
    }

    fun typeAttackOrRepairRange(scenario: Scenario, typeId: String): Pair<Double, Double>? {
        val def = scenario.unitDefinitions[typeId] ?: return null
        val combat = def.combat
        if (combat != null) {
            var maxR = combat.attackRange
            var minR = 0.0
            combat.namedWeapons?.byName?.values?.forEach { w ->
                val wMax = w.maximumRange ?: combat.attackRange
                if (w.canShoot && wMax > maxR) maxR = wMax
                if (w.canShoot && w.minimumRange > minR) minR = w.minimumRange
            }
            def.customActions?.actions?.forEach { a ->
                val gl = a.groundLaunch
                if (gl != null && gl.range > maxR) maxR = gl.range
            }
            if (def.nuclearSilo?.kind == NuclearSiloKind.LAUNCHER) {
                minR = 260.0
                if (maxR < 9999.0) maxR = 9999.0
            }
            if (maxR > 0.0) return minR to maxR
        }
        val repair = def.builder?.range?.toDouble()
        if (repair != null && repair > 0.0 && def.building != null) {
            return 0.0 to repair
        }
        def.pointDefense?.takeIf { it.authored && it.range > 0.0 }?.let { pd ->
            return 0.0 to pd.range
        }
        return null
    }

    fun unitAttackRange(scenario: Scenario, unit: UnitObservation): Pair<Double, Double>? {
        var best: Pair<Double, Double>? = typeAttackOrRepairRange(scenario, unit.typeId)
        unit.attachmentOverview?.slots?.forEach { slot ->
            val slotRange = typeAttackOrRepairRange(scenario, slot.typeId)
            val curBest = best
            if (slotRange != null && (curBest == null || slotRange.second > curBest.second)) {
                best = slotRange
            }
        }
        return best
    }

    fun resolveTaskTargetPosition(
        scenario: Scenario,
        task: UnitTask,
        visibleById: Map<String, UnitObservation>,
    ): Position? = when (task.kind) {
        UnitTaskKind.BUILD -> task.snappedBuildPosition(scenario.unitDefinitions) ?: task.target
        UnitTaskKind.ATTACK,
        UnitTaskKind.CONSTRUCT,
        UnitTaskKind.RECLAIM,
        UnitTaskKind.LOAD_INTO,
        UnitTaskKind.LOAD_UP,
        -> task.targetUnitId?.let { visibleById[it]?.position } ?: task.target
        UnitTaskKind.GUARD -> task.targetUnitId?.let { visibleById[it]?.position } ?: task.target
        UnitTaskKind.MOVE,
        UnitTaskKind.ATTACK_MOVE,
        UnitTaskKind.PATROL,
        UnitTaskKind.RALLY_WAIT,
        UnitTaskKind.UNLOAD,
        -> task.target
    }

    fun smartTouchTap(
        session: SandboxSession,
        selectionController: SelectionController,
        orderDispatcher: MatchOrderDispatcher,
        position: Position,
        append: Boolean,
        minWorldRadius: Double,
        sameTypeViewportBounds: Pair<Position, Position>?,
        onClearSelectionFeedback: () -> Unit,
    ): SmartTouchTapOutcome {
        if (!session.isOpen) return SmartTouchTapOutcome.NO_OP
        val hitId = selectionController.unitAt(position, selectionOnly = true, minWorldRadius = minWorldRadius)
        val hitUnit = hitId?.let { session.frame.unitsById[it]?.takeIf { u -> u.alive } }
        val hitBp = if (hitUnit == null) session.blueprintAt(position, minWorldRadius = minWorldRadius) else null
        val controllableSel = session.hasControllableSelection()

        if (controllableSel) {
            if (hitUnit != null) {
                return handleControllableUnitTap(
                    session = session,
                    selectionController = selectionController,
                    orderDispatcher = orderDispatcher,
                    hitUnit = hitUnit,
                    position = position,
                    append = append,
                    sameTypeViewportBounds = sameTypeViewportBounds,
                )
            }
            if (hitBp != null) {
                if (orderDispatcher.selectedExpediteBuilderIds().isNotEmpty()) {
                    val res = orderDispatcher.commandSmartTarget(position, target = null, hitBlueprintId = hitBp.blueprintId, append = append)
                    return if (res is ActionResult.Accepted) SmartTouchTapOutcome.ORDER_ISSUED else SmartTouchTapOutcome.ORDER_REJECTED
                }
                session.selectBlueprint(hitBp.blueprintId)
                return SmartTouchTapOutcome.SELECTED_BLUEPRINT
            }
            if (orderDispatcher.hasMovableSelected() || orderDispatcher.hasRallyCapableFactorySelected()) {
                val res = orderDispatcher.commandSmartTarget(position, target = null, hitBlueprintId = null, append = append)
                val accepted = orderDispatcher.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                return if (accepted > 0) SmartTouchTapOutcome.ORDER_ISSUED else SmartTouchTapOutcome.ORDER_REJECTED
            }
            selectionController.clearSelection()
            onClearSelectionFeedback()
            return SmartTouchTapOutcome.CLEARED_SELECTION
        }

        if (hitUnit != null) {
            selectionController.selectUnitById(hitUnit.unitId, SelectionMode.REPLACE, position)
            return SmartTouchTapOutcome.SELECTED_UNIT
        }
        if (hitBp != null) {
            session.selectBlueprint(hitBp.blueprintId)
            return SmartTouchTapOutcome.SELECTED_BLUEPRINT
        }
        if (session.selectedIds.isNotEmpty() || session.selectedBlueprintId != null) {
            selectionController.clearSelection()
            onClearSelectionFeedback()
            return SmartTouchTapOutcome.CLEARED_SELECTION
        }
        return SmartTouchTapOutcome.NO_OP
    }

    private fun handleControllableUnitTap(
        session: SandboxSession,
        selectionController: SelectionController,
        orderDispatcher: MatchOrderDispatcher,
        hitUnit: UnitObservation,
        position: Position,
        append: Boolean,
        sameTypeViewportBounds: Pair<Position, Position>?,
    ): SmartTouchTapOutcome {
        if (hitUnit.ownerPlayerId != session.localPlayerId) {
            if (!session.isAlliedPlayer(hitUnit.ownerPlayerId)) {
                if (orderDispatcher.hasArmedSelected()) {
                    val res = orderDispatcher.commandSmartTarget(position, target = hitUnit, hitBlueprintId = null, append = append)
                    val accepted = orderDispatcher.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                    return if (accepted > 0) SmartTouchTapOutcome.ATTACK_ORDERED else SmartTouchTapOutcome.ORDER_REJECTED
                }
                selectionController.selectUnitById(hitUnit.unitId, SelectionMode.REPLACE, position)
                return SmartTouchTapOutcome.SELECTED_UNIT
            }
            if (orderDispatcher.canMaintainOrResumeTarget(hitUnit)) {
                val res = orderDispatcher.commandSmartTarget(position, target = hitUnit, hitBlueprintId = null, append = append)
                val accepted = orderDispatcher.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                return if (accepted > 0) SmartTouchTapOutcome.ORDER_ISSUED else SmartTouchTapOutcome.ORDER_REJECTED
            }
            selectionController.selectUnitById(hitUnit.unitId, SelectionMode.REPLACE, position)
            return SmartTouchTapOutcome.SELECTED_UNIT
        }
        if (orderDispatcher.canBoardOwnTransport(hitUnit) ||
            orderDispatcher.hasSelectedTransportForUnit(hitUnit) ||
            orderDispatcher.canMaintainOrResumeTarget(hitUnit)
        ) {
            val res = orderDispatcher.commandSmartTarget(position, target = hitUnit, hitBlueprintId = null, append = append)
            val accepted = orderDispatcher.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
            return if (accepted > 0) SmartTouchTapOutcome.ORDER_ISSUED else SmartTouchTapOutcome.ORDER_REJECTED
        }
        if (append) {
            selectionController.selectUnitById(hitUnit.unitId, SelectionMode.TOGGLE, position)
            return SmartTouchTapOutcome.SELECTED_UNIT
        }
        if (sameTypeViewportBounds != null) {
            val (tl, br) = sameTypeViewportBounds
            session.selectVisibleSameTypeInBounds(
                typeId = hitUnit.typeId,
                minX = tl.x,
                maxX = br.x,
                minY = tl.y,
                maxY = br.y,
                mode = SelectionMode.REPLACE,
            )
            return SmartTouchTapOutcome.SELECTED_SAME_TYPE
        }
        selectionController.selectUnitById(hitUnit.unitId, SelectionMode.REPLACE, position)
        return SmartTouchTapOutcome.SELECTED_UNIT
    }

    fun actionEvidencePayload(action: Action, result: ActionResult): Map<String, Any?> = mapOf(
        "type" to action.javaClass.simpleName,
        "actorPlayerId" to action.actorPlayerId,
        "unitId" to action.unitId,
        "target" to when (action) {
            is MoveAction -> action.target.fields()
            is AttackMoveAction -> action.target.fields()
            is GuardAction -> action.target?.fields()
            is PatrolAction -> action.target.fields()
            is RallyWaitAction -> action.target.fields()
            is BuildAction -> action.target.fields()
            is UnloadAction -> action.target?.fields()
            is UnitAction -> action.target?.fields()
            else -> null
        },
        "append" to when (action) {
            is MoveAction -> action.append.takeIf { it }
            is AttackMoveAction -> action.append
            is GuardAction -> action.append
            is AttackAction -> action.append.takeIf { it }
            is PatrolAction -> action.append
            is RallyWaitAction -> action.append
            is BuildAction -> action.append
            is ResumeConstructionAction -> action.append
            is RepairUnitAction -> action.append
            is ReclaimUnitAction -> action.append
            is LoadAction -> action.append.takeIf { it }
            is UnloadAction -> action.append.takeIf { it }
            else -> null
        },
        "targetUnitId" to when (action) {
            is AttackAction -> action.targetUnitId
            is GuardAction -> action.targetUnitId
            is ResumeConstructionAction -> action.targetUnitId
            is RepairUnitAction -> action.targetUnitId
            is ReclaimUnitAction -> action.targetUnitId
            is LoadAction -> action.targetUnitId
            else -> null
        },
        "upgradeId" to when (action) {
            is UpgradeAction -> action.upgradeId
            is CancelUpgradeAction -> action.upgradeId
            else -> null
        },
        "result" to result.fields(),
    ) + (if (action is BuildAction) mapOf("buildingTypeId" to action.buildingTypeId) else emptyMap()) +
        (if (action is SubmarineDepthAction) mapOf("surface" to action.surface) else emptyMap()) +
        (if (action is AmphibiousFlightAction) mapOf("flying" to action.flying) else emptyMap()) +
        (if (action is UnitAction) mapOf("actionName" to action.actionName, "cancelQueued" to action.cancelQueued) else emptyMap()) +
        (if (action is LoadAction) mapOf("direction" to action.direction.name) else emptyMap()) +
        (if (action is UnloadAction) mapOf("unloading" to action.unloading) else emptyMap()) +
        (
            if (action is RallyWaitAction) {
                mapOf(
                    "rallyTier" to action.tier.name,
                    "timeoutSteps" to action.timeoutSteps,
                )
            } else emptyMap()
        ) +
        (if (action is ReleaseRallyAction) mapOf("missionId" to action.missionId) else emptyMap()) +
        (
            when (action) {
                is MoveAction -> action.cohortBatchId
                is AttackMoveAction -> action.cohortBatchId
                is PatrolAction -> action.cohortBatchId
                is RallyWaitAction -> action.cohortBatchId
                else -> null
            }?.let { mapOf("cohortBatchId" to it) } ?: emptyMap()
        ) +
        (
            when (action) {
                is MoveAction -> action.formationTargetHeading
                is AttackMoveAction -> action.formationTargetHeading
                is PatrolAction -> action.formationTargetHeading
                else -> null
            }?.let { mapOf("formationTargetHeading" to it) } ?: emptyMap()
        ) +
        (
            if ((action is MoveAction && action.cohortEscort) ||
                (action is AttackMoveAction && action.cohortEscort) ||
                (action is GuardAction && action.cohortEscort) ||
                (action is PatrolAction && action.cohortEscort) ||
                (action is RallyWaitAction && action.cohortEscort)
            ) mapOf("cohortEscort" to true) else emptyMap()
        )
}

internal fun SandboxSession.unitDefinitionForView(typeId: String): UnitDefinition? =
    scenario.unitDefinitions[typeId]

internal fun SandboxSession.movementCollisionForView(unit: UnitObservation): MovementCollisionShape? =
    DiagnosticSceneProjector.mobileShapeForView(unit, scenario.unitDefinitions)

internal fun SandboxSession.hasContactLayerForView(unit: UnitObservation): Boolean =
    DiagnosticSceneProjector.hasContactLayerForView(unit, scenario.unitDefinitions)

internal fun SandboxSession.displayRadiusForView(typeId: String): Double =
    renderResources.units[typeId]?.displayRadius ?: (scenario.unitDefinitions[typeId]?.radius ?: 16.0)

internal fun SandboxSession.typeAttackOrRepairRange(typeId: String): Pair<Double, Double>? =
    SessionInspectionAndBlueprintFacade.typeAttackOrRepairRange(scenario, typeId)

internal fun SandboxSession.unitAttackRange(unit: UnitObservation): Pair<Double, Double>? =
    SessionInspectionAndBlueprintFacade.unitAttackRange(scenario, unit)

internal fun SandboxSession.resolveTaskTargetPosition(
    task: UnitTask,
    visibleById: Map<String, UnitObservation>,
): Position? = SessionInspectionAndBlueprintFacade.resolveTaskTargetPosition(scenario, task, visibleById)

internal fun SandboxSession.touchUnitAt(position: Position, minWorldRadius: Double = 0.0): String? =
    selectionControllerForExtensions.unitAt(position, selectionOnly = true, minWorldRadius = minWorldRadius)

internal fun SandboxSession.isTouchInspectableCommandTarget(target: UnitObservation): Boolean {
    if (!hasControllableSelection()) return false
    if (target.ownerPlayerId != localPlayerId) return true
    val od = orderDispatcherForExtensions
    return od.canBoardOwnTransport(target) ||
        od.hasSelectedTransportForUnit(target) ||
        od.canMaintainOrResumeTarget(target)
}

internal fun SandboxSession.sandboxPickTargetAt(position: Position, requiresHealth: Boolean): String? =
    selectionControllerForExtensions.sandboxPickTargetAt(position, requiresHealth)

internal fun SandboxSession.unitDisplayRadius(typeId: String): Double =
    scenario.unitDefinitions[typeId]?.displayRadius ?: 20.0

internal fun SandboxSession.isBuilderType(typeId: String): Boolean =
    scenario.unitDefinitions[typeId]?.builder != null

internal fun SandboxSession.selectBlueprint(blueprintId: String?): Boolean =
    selectionControllerForExtensions.selectBlueprint(blueprintId)

internal fun SandboxSession.blueprintAt(
    position: Position,
    minWorldRadius: Double = 0.0,
): ConstructionBlueprint? =
    if (!isOpen) null else BlueprintPlanningModel.blueprintAt(observation, scenario.unitDefinitions, position, minWorldRadius)

internal fun SandboxSession.destroyedRuinAt(
    position: Position,
    minWorldRadius: Double = 0.0,
): DestroyedBuildingRecord? =
    if (!isOpen) null else BlueprintPlanningModel.destroyedRuinAt(observation, scenario.unitDefinitions, position, minWorldRadius)

internal fun SandboxSession.extractBlueprintStamp(a: Position, b: Position): BlueprintStampTemplate? =
    if (!isOpen) null else BlueprintPlanningModel.extractBlueprintStamp(observation, localPlayerId, scenario.unitDefinitions, a, b)

internal fun SandboxSession.previewBlueprintStamp(
    template: BlueprintStampTemplate,
    cursor: Position,
    forceBaseTier: Boolean,
): BlueprintStampPreview? =
    if (!isOpen) null else BlueprintPlanningModel.previewBlueprintStamp(observation, scenario.unitDefinitions, template, cursor, forceBaseTier)

internal fun SandboxSession.previewBlueprint(
    typeId: String,
    order: Position,
    checkQueuedSelfOverlap: Boolean = true,
): ConstructionPreview? = orderDispatcherForExtensions.previewBlueprint(typeId, order, checkQueuedSelfOverlap)

internal fun SandboxSession.placeBlueprints(placements: List<BlueprintPlacementRequest>): ActionResult? =
    if (isAllAiSpectator) null else orderDispatcherForExtensions.placeBlueprints(placements)

internal fun SandboxSession.cancelBlueprints(
    blueprintIds: Set<String> = emptySet(),
    areaMin: Position? = null,
    areaMax: Position? = null,
): ActionResult? = if (isAllAiSpectator) null else orderDispatcherForExtensions.cancelBlueprints(blueprintIds, areaMin, areaMax)

internal fun SandboxSession.expediteBlueprint(
    blueprintId: String,
    builderUnitIds: List<String>,
    append: Boolean = false,
): ActionResult? = if (isAllAiSpectator) null else orderDispatcherForExtensions.expediteBlueprint(blueprintId, builderUnitIds, append)

internal fun SandboxSession.rebuildDestroyed(
    recordIds: Set<String> = emptySet(),
    areaMin: Position? = null,
    areaMax: Position? = null,
    forceBaseTier: Boolean = false,
): ActionResult? = if (isAllAiSpectator) null else orderDispatcherForExtensions.rebuildDestroyed(recordIds, areaMin, areaMax, forceBaseTier)

internal fun SandboxSession.eraseDestroyedRecords(
    recordIds: Set<String> = emptySet(),
    areaMin: Position? = null,
    areaMax: Position? = null,
): ActionResult? = if (isAllAiSpectator) null else orderDispatcherForExtensions.eraseDestroyedRecords(recordIds, areaMin, areaMax)

internal fun SandboxSession.deleteSelected(): ActionResult? =
    if (isAllAiSpectator) null else orderDispatcherForExtensions.deleteSelected()

internal fun SandboxSession.isEmptyOrBuildersOnlySelection(): Boolean =
    isOpen && BlueprintPlanningModel.isEmptyOrBuildersOnly(selectedIds, frame.unitsById, localPlayerId, scenario.unitDefinitions)

internal fun SandboxSession.saveGroup(index: Int) = selectionControllerForExtensions.saveGroup(index)

internal fun SandboxSession.appendGroup(index: Int) = selectionControllerForExtensions.appendGroup(index)

internal fun SandboxSession.stealGroup(index: Int, appendToTarget: Boolean = false) =
    selectionControllerForExtensions.stealGroup(index, appendToTarget)

internal fun SandboxSession.recallGroup(index: Int, additive: Boolean = false): Position? =
    selectionControllerForExtensions.recallGroup(index, additive)

package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.navigation.PathSearchReason
import com.rustedwarfare.reforge.core.navigation.PathWorkBudget
import com.rustedwarfare.reforge.core.navigation.RouteOccupancy
import com.rustedwarfare.reforge.core.navigation.TacticalRouteResolution
import com.rustedwarfare.reforge.core.navigation.TacticalUnreachablePolicy
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.economy.*

/**
 * Narrow runtime seam exposing the active [StepState] and minimal cross-subsystem hooks to
 * [CombatSimulation] and [MatchRuleEngine], eliminating their full reverse coupling to
 * [SimulationContext] (`ENG-P024-001` / `ADR-020`).
 */
internal interface StepRuntimeAccess {
    val currentStepState: StepState
    val currentScenario: Scenario?
    val world: WorldHandle
    val knowledgeRules: KnowledgeRules?
    val steeringFaultHook: ((MutableUnit) -> Unit)?
    val currentRecordingStepIndex: Long

    fun shootActions(unit: MutableUnit, target: MutableUnit, names: List<String>)
    fun allocateObjectId(): Long
    fun orderedUnits(): Collection<MutableUnit>
    fun forEachSubWorld(block: () -> Unit)

    fun visionFor(playerId: String): VisionSnapshot?
    fun isVisibleTo(playerId: String, storedPosition: Position, nativeTransportPlacement: Boolean = false): Boolean
    fun onUnitDestroyed(victim: MutableUnit, killerPlayerId: String?)
    fun processDeath(victim: MutableUnit, killerPlayerId: String? = null)
    fun rejectAction(action: Action, code: String, message: String): ActionResult.Rejected
    fun checkTouchdownBlockers(
        worker: MutableUnit,
        blueprintId: String,
        position: Position,
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        placementCells: Set<Pair<Int, Int>>,
        stepIndex: Long,
    ): BlueprintWorkScheduler.TouchdownClearanceResult
    fun clearBuilderBlueprintTasks(stepState: StepState, ownerPlayerId: String, removedBlueprintIds: Set<String>)

    fun plannedKnowledgeRevision(unit: MutableUnit): Long
    fun plannedBuildingRevision(unit: MutableUnit): Long
    fun resolveBudgetedTacticalRoute(
        unit: MutableUnit,
        map: MapDefinition,
        actionId: String,
        atStep: Long?,
        target: Position,
        reason: PathSearchReason,
        executionStep: Long,
        start: Position = unit.position,
        targetRange: Double = 0.0,
        occupancy: RouteOccupancy? = null,
        occupantIds: List<String> = emptyList(),
        isRepair: Boolean = false,
        preservedPrefix: List<Position> = emptyList(),
        preservedSuffix: List<Position> = emptyList(),
        fallbackFullTarget: Position? = null,
        budgetOverride: PathWorkBudget? = null,
        mustCompleteInStep: Boolean = false,
        unreachablePolicy: TacticalUnreachablePolicy = TacticalUnreachablePolicy.CANCEL_ROUTE,
    ): TacticalRouteResolution
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.UnitSkillPolicy
import com.rustedwarfare.reforge.core.content.conversionFieldView
import com.rustedwarfare.reforge.core.content.conversionSchemas
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import java.util.Collections
import java.util.IdentityHashMap
import com.rustedwarfare.reforge.core.sim.benchmarks.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

class SimulationContext internal constructor(
    internal val movePlanningBudgetPerStep: Int = MOVE_PLANNING_WORK_PER_STEP,
    internal val routePreparationBudget: (Long) -> Int = { 8 },
    internal val pathPolicy: ClearanceAStarPolicy = ClearanceAStarPolicy.DEFAULT,
    internal val steeringFaultHook: ((MutableUnit) -> Unit)? = null,
    initialKinematicsConfig: KinematicsExperimentConfig = KinematicsExperimentConfig.DEFAULT,
) {
    private val steps = CandidateSteps()
    internal val stepsHandle: CandidateSteps get() = steps
    internal val currentStepState: StepState get() = steps.current
    private val stepRuntimeAccess: StepRuntimeAccess = object : StepRuntimeAccess {
        override val currentStepState: StepState get() = this@SimulationContext.currentStepState
        override val currentScenario: Scenario? get() = this@SimulationContext.currentScenario
        override val world: WorldHandle get() = this@SimulationContext.world
        override val knowledgeRules: KnowledgeRules? get() = this@SimulationContext.knowledgeRules
        override val steeringFaultHook: ((MutableUnit) -> Unit)? get() = this@SimulationContext.steeringFaultHook
        override val currentRecordingStepIndex: Long get() = this@SimulationContext.currentRecordingStepIndex
        override fun shootActions(unit: MutableUnit, target: MutableUnit, names: List<String>) {
            val input = checkNotNull(currentScenario)
            val bus = currentStepState.modBus ?: return
            val actor = bus.actors[unit.worldId to unit.unitId] ?: return
            val actions = unit.definition.modActions?.actions ?: return
            val exec = ModActionExecutor(currentStepState, input, bus, this@SimulationContext)
            exec.source = target
            val original = unit.definition
            for (name in names) {
                if (!unit.alive || unit.definition !== original) break
                exec.execute(unit, actor, actions.getValue(name), target.position)
            }
        }
        override fun allocateObjectId(): Long = this@SimulationContext.allocateObjectId()
        override fun orderedUnits(): Collection<MutableUnit> = this@SimulationContext.orderedUnits()
        override fun forEachSubWorld(block: () -> Unit) = this@SimulationContext.subWorldCoordinator.forEachSubWorld(block)
        override fun visionFor(playerId: String): VisionSnapshot? = this@SimulationContext.matchRules.visionFor(playerId)
        override fun isVisibleTo(playerId: String, storedPosition: Position, nativeTransportPlacement: Boolean): Boolean =
            this@SimulationContext.matchRules.isVisibleTo(playerId, storedPosition, nativeTransportPlacement)
        override fun onUnitDestroyed(victim: MutableUnit, killerPlayerId: String?) =
            this@SimulationContext.matchRules.onUnitDestroyed(victim, killerPlayerId)
        override fun processDeath(victim: MutableUnit, killerPlayerId: String?) =
            this@SimulationContext.combat.processDeath(victim, killerPlayerId)
        override fun rejectAction(action: Action, code: String, message: String): ActionResult.Rejected =
            this@SimulationContext.commands.reject(action, code, message)
        override fun checkTouchdownBlockers(
            worker: MutableUnit,
            blueprintId: String,
            position: Position,
            definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
            placementCells: Set<Pair<Int, Int>>,
            stepIndex: Long,
        ): BlueprintWorkScheduler.TouchdownClearanceResult =
            this@SimulationContext.blueprintScheduler.checkAndYieldTouchdownBlockers(
                worker,
                blueprintId,
                position,
                definition,
                placementCells,
                checkNotNull(this@SimulationContext.currentScenario),
                stepIndex,
            )
        override fun clearBuilderBlueprintTasks(
            stepState: StepState,
            ownerPlayerId: String,
            removedBlueprintIds: Set<String>,
        ) = this@SimulationContext.clearBuilderBlueprintTasks(stepState, ownerPlayerId, removedBlueprintIds)
        override fun plannedKnowledgeRevision(unit: MutableUnit): Long =
            this@SimulationContext.movementPlanning.plannedKnowledgeRevision(unit)
        override fun plannedBuildingRevision(unit: MutableUnit): Long =
            this@SimulationContext.movementPlanning.plannedBuildingRevision(unit)
        override fun resolveBudgetedTacticalRoute(
            unit: MutableUnit,
            map: MapDefinition,
            actionId: String,
            atStep: Long?,
            target: Position,
            reason: PathSearchReason,
            executionStep: Long,
            start: Position,
            targetRange: Double,
            occupancy: RouteOccupancy?,
            occupantIds: List<String>,
            isRepair: Boolean,
            preservedPrefix: List<Position>,
            preservedSuffix: List<Position>,
            fallbackFullTarget: Position?,
            budgetOverride: PathWorkBudget?,
            mustCompleteInStep: Boolean,
            unreachablePolicy: TacticalUnreachablePolicy,
        ): TacticalRouteResolution = this@SimulationContext.movementPlanning.resolveBudgetedTacticalRoute(
            unit, map, actionId, atStep, target, reason, executionStep, start, targetRange, occupancy, occupantIds,
            isRepair, preservedPrefix, preservedSuffix, fallbackFullTarget, budgetOverride, mustCompleteInStep, unreachablePolicy,
        )
    }
    internal val matchRules = MatchRuleEngine(stepRuntimeAccess)
    internal val combat = CombatSimulation(stepRuntimeAccess)
    internal val commands = CommandDispatcher(this)
    internal val tacticalTasks = TacticalTaskDriver(this)
    internal val sandboxCommands = SandboxCommandExecutor(this)
    internal val worldPrimitives = com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitives(this)
    internal val scriptBus = com.rustedwarfare.reforge.core.sim.script.ScriptStepBus()
    internal val aiSession = AiSessionHost(this)
    internal val observations = WorldObservationBuilder(this)
    internal val movementPlanning = MovementPlanningCoordinator(this)
    internal val blueprintScheduler = BlueprintWorkScheduler(this)
    internal val subWorldCoordinator = SubWorldRuntimeCoordinator(this)
    private val fogBridge = SimulationFogAndSandboxBridge(this)
    internal val fogBridgeHandle: SimulationFogAndSandboxBridge get() = fogBridge
    private val stepRunner = SimulationStepRunner(this, fogBridge)
    internal var activeCandidateRollback: PathSearchRollback? = null
    internal val totalCompletedTransfers: Long get() = steps.current.totalCompletedTransfers
    internal val totalHysteresisSkips: Long get() = steps.current.totalHysteresisSkips

    internal var trafficSeparationEnabled = true
    var kinematicsConfig: KinematicsExperimentConfig = initialKinematicsConfig
        private set
    internal var localAvoidancePolicy: LocalAvoidancePolicy? = null
        private set
    internal var flowCostModulator: FlowCostModulator? = null
        private set
    val totalLp2dCount: Long get() = steps.current.lp2dCount
    val totalLp3dFallbackCount: Long get() = steps.current.lp3dFallbackCount
    private var shardedAvoidanceSolver: DeterministicShardedAvoidanceSolver? = null
    internal val shardedAvoidancePreparedCount: Long get() = shardedAvoidanceSolver?.totalPreparedCount ?: 0L
    internal val shardedAvoidanceHitCount: Long get() = shardedAvoidanceSolver?.totalHitCount ?: 0L
    internal val shardedAvoidanceMissCount: Long get() = shardedAvoidanceSolver?.totalMissCount ?: 0L
    internal val shardedAvoidanceParallelBatches: Long get() = shardedAvoidanceSolver?.totalParallelBatches ?: 0L
    internal val shardedAvoidanceFirstMiss: String? get() = shardedAvoidanceSolver?.firstMissDiagnostic

    /** Read-only sharded pre-solve and guidance reuse statistics for the current simulation context. */
    fun shardedAvoidanceStats(): com.rustedwarfare.reforge.core.navigation.ShardedAvoidanceStats {
        val solver = shardedAvoidanceSolver
        return com.rustedwarfare.reforge.core.navigation.ShardedAvoidanceStats(
            preparedCount = solver?.totalPreparedCount ?: 0L,
            hitCount = solver?.totalHitCount ?: 0L,
            missCount = solver?.totalMissCount ?: 0L,
            guidanceHitCount = solver?.totalGuidanceHitCount ?: 0L,
            parallelBatches = solver?.totalParallelBatches ?: 0L,
            firstMissDiagnostic = solver?.firstMissDiagnostic,
        )
    }

    fun configureKinematics(config: KinematicsExperimentConfig) {
        val prevThreads = kinematicsConfig.avoidanceThreads
        kinematicsConfig = config
        if (!closed) {
            subWorldCoordinator.updateSpatialForceStrict(config.envelopeMode)
        }
        if (prevThreads != config.avoidanceThreads) {
            shardedAvoidanceSolver?.close()
            shardedAvoidanceSolver = null
        }
    }

    /**
     * Installs or clears a Track A pluggable [LocalAvoidancePolicy] (`ADR-024 §2.4`).
     * Passing `null` or [LocalAvoidancePolicy.DEFAULT] restores the built-in solver with zero overhead.
     */
    fun setLocalAvoidancePolicy(policy: LocalAvoidancePolicy?) {
        localAvoidancePolicy = if (policy === LocalAvoidancePolicy.DEFAULT) null else policy
        if (localAvoidancePolicy == null && kinematicsConfig.avoidanceThreads <= 1) {
            shardedAvoidanceSolver?.close()
            shardedAvoidanceSolver = null
        }
    }

    /**
     * Installs or clears a Track A pluggable [FlowCostModulator] (`ADR-024 §2.4`).
     * Passing `null` or [FlowCostModulator.NONE] restores unweighted Eikonal costs with zero overhead.
     */
    fun setFlowCostModulator(modulator: FlowCostModulator?) {
        val effective = if (modulator === FlowCostModulator.NONE) null else modulator
        flowCostModulator = effective
        if (!closed) {
            flowFields.flowCostModulator = effective
        }
    }

    internal fun recordLpSolve(used3dFallback: Boolean) {
        steps.current.lp2dCount++
        if (used3dFallback) steps.current.lp3dFallbackCount++
    }

    /**
     * Samples authoritative hard-terrain penetration, pairwise rigid-core overlap, strong-soft
     * elastic compression, and cumulative 2D/3D LP counts for Track A 4D metrics (`ENG-P027-007`).
     */
    fun sampleKinematicsSafetyMetrics(): KinematicsSafetySnapshot =
        KinematicsSafetySampler.sample(this)

    internal fun activeShardedAvoidanceSolver(): DeterministicShardedAvoidanceSolver? {
        val threads = kinematicsConfig.avoidanceThreads.coerceAtLeast(1)
        if (threads <= 1 && localAvoidancePolicy == null) return null
        val targetThreads = effectiveAvoidanceThreads
        val existing = shardedAvoidanceSolver
        if (existing != null && existing.threadCount == targetThreads) {
            return existing
        }
        existing?.close()
        return DeterministicShardedAvoidanceSolver(targetThreads).also { shardedAvoidanceSolver = it }
    }

    internal fun consumePreSampledGuidance(
        unit: MutableUnit,
        terrain: PlanningTerrain,
        routeWaypoint: Position,
        pathSize: Int,
        executionStep: Long,
    ): NavigationGuidance.Sample? = shardedAvoidanceSolver?.consumeGuidance(
        host = movementPlanning.movementHost,
        unit = unit,
        terrain = terrain,
        routeWaypoint = routeWaypoint,
        pathSize = pathSize,
        executionStep = executionStep,
    )

    internal fun consumePreEvaluatedEscortPacing(unit: MutableUnit): CohortCoordinator.EscortPacingAdvice? =
        shardedAvoidanceSolver?.consumeEscortPacing(movementPlanning.movementHost, unit)

    internal fun consumePreSolvedAvoidance(
        host: UnitMovementHost,
        unit: MutableUnit,
        terrain: PlanningTerrain,
        movement: MovementProfile,
        desiredTarget: Position,
        baseSpeedTarget: Double,
        maximumSpeed: Double,
        finalPoint: Boolean,
        delta: Double,
        terminalDockingWeight: Double,
        ignoredContactUnitId: String?,
        engagementArcCenter: Position?,
        engagementArcRadius: Double,
        protectedClusterKey: Any?,
    ): LocomotionModule.SolveResult? = shardedAvoidanceSolver?.consume(
        host = host,
        unit = unit,
        terrain = terrain,
        movement = movement,
        desiredTarget = desiredTarget,
        baseSpeedTarget = baseSpeedTarget,
        maximumSpeed = maximumSpeed,
        finalPoint = finalPoint,
        delta = delta,
        terminalDockingWeight = terminalDockingWeight,
        ignoredContactUnitId = ignoredContactUnitId,
        engagementArcCenter = engagementArcCenter,
        engagementArcRadius = engagementArcRadius,
        protectedClusterKey = protectedClusterKey,
    )
    internal val trafficSeparationInterventions: Long get() = steps.current.separationInterventions
    val materializedObservationCount: Long get() = observations.materializedObservationCount
    internal val planningTerrainCacheHits: Long get() = movementPlanning.planningTerrainCacheHits
    internal val planningTerrainCacheMisses: Long get() = movementPlanning.planningTerrainCacheMisses

    internal fun resetPlanningTerrainCacheStats() = movementPlanning.resetPlanningTerrainCacheStats()

    internal val soundAuthority = SoundAuthority()
    private var activeWorld: WorldHandle? = null
    internal val activeWorldOrNull: WorldHandle? get() = activeWorld
    val world: WorldHandle get() = checkNotNull(activeWorld) { "Simulation is closed" }
    private var scenario: Scenario? = null
    internal val rootScenario: Scenario? get() = subWorldCoordinator.rootScenario ?: scenario
    internal val currentScenario: Scenario? get() = subWorldCoordinator.currentMountedScenarioView() ?: scenario
    private var passageAdmission: PassageAdmission? = null
    internal val passageAdmissionHandle: PassageAdmission? get() = passageAdmission
    @get:JvmName("getUnits")
    internal val units: MutableMap<String, MutableUnit>
        get() = steps.current.units
    internal val projectiles: MutableList<MutableProjectile>
        get() = steps.current.projectiles
    internal var combatFrame: Int
        get() = steps.current.combatFrame
        private set(value) { steps.current.combatFrame = value }
    internal fun incrementCombatFrame() { combatFrame += 1 }
    internal var nextObjectId: Long
        get() = steps.current.nextObjectId
        set(value) { steps.current.nextObjectId = value }
    internal fun allocateObjectId(): Long {
        val id = steps.current.nextObjectId
        steps.current.nextObjectId = Math.addExact(id, 1L)
        return id
    }
    internal var lastBirthSerial: Long
        get() = steps.current.lastBirthSerial
        private set(value) { steps.current.lastBirthSerial = value }
    internal var buildingWork: BuildingWork
        get() = steps.current.buildingWork
        set(value) { steps.current.buildingWork = value }
    internal var productionLedger: ProductionLedger?
        get() = steps.current.productionLedger
        set(value) { steps.current.productionLedger = value }
    internal var ordinaryUpgrades: OrdinaryUpgrades?
        get() = steps.current.ordinaryUpgrades
        set(value) { steps.current.ordinaryUpgrades = value }
    internal var missileTargets: MissileTargetIndex?
        get() = steps.current.missileTargets
        set(value) { steps.current.missileTargets = value }
    internal val spatialIndex: WorldSpatialIndex
        get() = steps.current.spatialIndex
    internal val flowFields: ChunkedFlowFieldAdapter
        get() = steps.current.flowFields
    internal var buildingTerrain: BuildingTerrain?
        get() = steps.current.buildingTerrain
        set(value) { steps.current.buildingTerrain = value }
    internal var buildingKnowledge: Map<String, BuildingKnowledge>
        get() = steps.current.buildingKnowledge
        set(value) { steps.current.buildingKnowledge = value }
    internal var pendingBuildingDiscoveries: Map<String, Map<Pair<Int, Int>, Long>>
        get() = steps.current.pendingBuildingDiscoveries
        set(value) { steps.current.pendingBuildingDiscoveries = value }
    private var worldGeneration: Long = 0
    internal val currentWorldGeneration: Long get() = worldGeneration
    private var closed: Boolean = true
    internal val isClosed: Boolean get() = closed
    internal var stepIndex: Long
        get() = steps.current.stepIndex
        private set(value) { steps.current.stepIndex = value }
    internal var simulationTime: Double
        get() = steps.current.simulationTime
        private set(value) { steps.current.simulationTime = value }
    internal var hasAdvanced: Boolean
        get() = steps.current.hasAdvanced
        private set(value) { steps.current.hasAdvanced = value }
    /** True once at least one simulation step has been committed on this open world. */
    val hasAdvancedSteps: Boolean get() = steps.current.hasAdvanced
    internal var activeAdvancingStepIndex: Long? = null
    internal val currentRecordingStepIndex: Long
        get() = activeAdvancingStepIndex ?: stepIndex
    internal var revision: Long
        get() = steps.current.revision
        private set(value) { steps.current.revision = value }
    internal val pendingEvents: MutableList<Event>
        get() = steps.current.pendingEvents
    internal val pendingProjectileEvents: MutableList<ProjectileEventObservation>
        get() = steps.current.pendingProjectileEvents
    internal val pendingActionResults: MutableList<ActionResult>
        get() = steps.current.pendingActionResults
    internal val committedObservation: Observation? get() = steps.current.committedObservation
    internal fun clearLatestObservation() = steps.current.publication.invalidate()
    internal val scheduledActions: MutableList<Action>
        get() = steps.current.scheduledActions
    internal val actionIds = mutableSetOf<String>()
    internal val actionResultOwners: IdentityHashMap<ActionResult, String>
        get() = steps.current.actionResultOwners
    internal val playerActionRevisions: MutableMap<String, Long>
        get() = steps.current.playerActionRevisions
    internal var knowledgeStores: Map<String, PlayerTerrainKnowledge>?
        get() = steps.current.knowledgeStores
        set(value) { steps.current.knowledgeStores = value }
    /** Immutable rules captured on the same successful commit boundary as [knowledgeStores]. */
    internal var knowledgeRules: KnowledgeRules? = null
    internal var automaticVisionSnapshots: Map<String, VisionSnapshot>?
        get() = steps.current.automaticVisionSnapshots
        set(value) { steps.current.automaticVisionSnapshots = value }
    internal var pathDiagnostics: MutableList<PathSearchSample>?
        get() = steps.current.pathDiagnostics
        set(value) { steps.current.pathDiagnostics = value }
    private var motionDiagnostics: MutableList<MotionStepSample>?
        get() = steps.current.motionDiagnostics
        set(value) { steps.current.motionDiagnostics = value }
    internal val pendingKnowledgeDiscoveries: MutableMap<String, MutableMap<Pair<Int, Int>, Long>>
        get() = steps.current.pendingKnowledgeDiscoveries
    var hotspotCollector: SimHotspotCollector? = null
    val projectileCountForProfiler: Int get() = projectiles.size
    val liveUnitCountForProfiler: Int get() = units.values.count { it.alive }
    val activeFlowFieldCountForProfiler: Int get() = steps.current.flowFields.activeSubscriberFieldCount()
    val cachedFlowFieldCountForProfiler: Int get() = steps.current.flowFields.activeFieldCount()

    // Initial IDs precede the reserved production keys; births append in creation order.
    // Public observation sorting is separate from deterministic gameplay traversal.
    internal fun orderedUnits(): Collection<MutableUnit> = units.values

    fun prewarmNavigationTerrains() = movementPlanning.prewarmNavigationTerrains()

    fun enablePathDiagnostics(world: WorldHandle) {
        checkPathDiagnosticsWorld(world)
        if (pathDiagnostics != null) throw PathDiagnosticsException("already-enabled", "Path diagnostics are already enabled")
        pathDiagnostics = mutableListOf()
    }

    fun drainPathDiagnostics(world: WorldHandle): List<PathSearchSample> {
        checkPathDiagnosticsWorld(world)
        val samples = pathDiagnostics ?: throw PathDiagnosticsException("not-enabled", "Path diagnostics are not enabled")
        val drained = Collections.unmodifiableList(ArrayList(samples))
        samples.clear()
        return drained
    }

    /** Separate opt-in avoids retaining per-step history for existing search-only consumers. */
    fun enablePlanningWorkDiagnostics(world: WorldHandle) {
        checkPathDiagnosticsWorld(world)
        if (steps.current.planningWorkDiagnostics != null)
            throw PathDiagnosticsException("already-enabled", "Planning work diagnostics are already enabled")
        steps.current.planningWorkDiagnostics = mutableListOf()
    }

    /** Trusted-host work accounting; never projected to player observations. */
    fun drainPlanningWorkDiagnostics(world: WorldHandle): List<PlanningWorkSample> {
        checkPathDiagnosticsWorld(world)
        val samples = steps.current.planningWorkDiagnostics
            ?: throw PathDiagnosticsException("not-enabled", "Planning work diagnostics are not enabled")
        val drained = Collections.unmodifiableList(ArrayList(samples))
        samples.clear()
        return drained
    }

    private fun checkPathDiagnosticsWorld(world: WorldHandle) {
        if (closed) throw PathDiagnosticsException("closed", "Simulation is closed")
        if (world !== activeWorld) throw PathDiagnosticsException("stale-world", "Path diagnostics belong to a different world")
    }

    internal var stepDiagnostics: StepDiagnostics? = null

    val effectiveAvoidanceThreads: Int
        get() = kinematicsConfig.avoidanceThreads.coerceAtMost(DeterministicShardedAvoidanceSolver.MAX_SOLVER_THREADS)

    /** Explicit trusted-host opt-in, separate from both host and player observation DTOs. */
    fun enableMotionDiagnostics(world: WorldHandle) {
        checkMotionDiagnosticsWorld(world)
        if (motionDiagnostics != null) throw MotionDiagnosticsException("already-enabled", "Motion diagnostics are already enabled")
        motionDiagnostics = mutableListOf()
    }

    fun drainMotionDiagnostics(world: WorldHandle): List<MotionStepSample> {
        checkMotionDiagnosticsWorld(world)
        val samples = motionDiagnostics ?: throw MotionDiagnosticsException("not-enabled", "Motion diagnostics are not enabled")
        val result = immutable(samples)
        samples.clear()
        return result
    }

    fun enableRouteContinuationDiagnostics(world: WorldHandle) {
        checkMotionDiagnosticsWorld(world)
        check(steps.current.routeContinuationDiagnostics == null) { "Route continuation diagnostics are already enabled" }
        steps.current.routeContinuationDiagnostics = mutableListOf()
    }

    fun drainRouteContinuationDiagnostics(world: WorldHandle): List<RouteContinuationSample> {
        checkMotionDiagnosticsWorld(world)
        val samples = checkNotNull(steps.current.routeContinuationDiagnostics) { "Route continuation diagnostics are not enabled" }
        val result = immutable(samples)
        samples.clear()
        return result
    }

    private fun checkMotionDiagnosticsWorld(world: WorldHandle) {
        if (closed) throw MotionDiagnosticsException("closed", "Simulation is closed")
        if (world !== activeWorld) throw MotionDiagnosticsException("stale-world", "Motion diagnostics belong to a different world")
    }

    companion object {
        const val SPECTATOR_VIEWER_ID: String = "spectator"
        internal const val MOVE_PLANNING_WORK_PER_STEP = 512
        internal const val FAST_STALL_TICKS = 12L
        internal const val PRODUCED_UNIT_PREFIX = "produced:"
        internal const val CONSTRUCTED_UNIT_PREFIX = "constructed:"
        internal const val ROUTE_FAILURE_TICKS = 420L

        internal fun isValidActionId(value: String): Boolean {
            if (value.isEmpty()) return false
            for (i in 0 until value.length) {
                val c = value[i]
                val ok = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') ||
                    c == '.' || c == '_' || c == ':' || c == '-'
                if (!ok) return false
            }
            return true
        }

        fun initialize(
            scenario: Scenario,
            kinematicsConfig: KinematicsExperimentConfig = KinematicsExperimentConfig.DEFAULT,
        ): InitResult = SimulationContext(initialKinematicsConfig = kinematicsConfig).initializeInternal(scenario)
    }

    fun initialize(scenario: Scenario): InitResult = initializeInternal(scenario)

    fun reopen(scenario: Scenario): InitResult = initializeInternal(scenario)

    /** Explicit trusted-host opt-in only; no vision production or simulation scheduling occurs here. */
    fun enableKnowledge(world: WorldHandle, rules: KnowledgeRules) = fogBridge.enableKnowledge(world, rules)

    fun acceptVisibleTerrain(world: WorldHandle, playerId: String, visibleTerrain: List<VisibleTerrainCell>) =
        fogBridge.acceptVisibleTerrain(world, playerId, visibleTerrain)

    fun knowledgeSnapshot(world: WorldHandle, playerId: String): KnowledgeSnapshot =
        fogBridge.knowledgeSnapshot(world, playerId)

    fun visionSnapshot(world: WorldHandle, playerId: String): VisionSnapshot =
        fogBridge.visionSnapshot(world, playerId)

    fun livingOwnUnitIds(world: WorldHandle, playerId: String): Set<String> =
        collectLivingOwnIds(world, playerId)

    internal fun checkKnowledgeWorld(world: WorldHandle) {
        if (closed) throw KnowledgeException("closed", "Simulation is closed")
        if (world !== activeWorld) throw KnowledgeException("stale-world", "Knowledge access belongs to a different world")
    }


    fun close(): CloseResult {
        if (closed) return CloseResult.AlreadyClosed
        closed = true
        shardedAvoidanceSolver?.close()
        shardedAvoidanceSolver = null
        subWorldCoordinator.closeAllKnowledgeStores()
        subWorldCoordinator.reset()
        knowledgeRules = null
        activeCandidateRollback = null
        stepDiagnostics = null
        recorder = null
        isReplayWorld = false
        activeWorld = null
        this.scenario = null
        passageAdmission = null
        matchRules.resetCaches()
        combat.resetCaches()
        steps.reset()
        actionIds.clear()
        observations.reset()
        aiSession.onWorldClosed()
        stepRunner.resetTransientState()
        return CloseResult.Closed
    }

    fun registerAiController(world: WorldHandle, playerId: String, controller: AiController) =
        aiSession.registerAiController(world, playerId, controller)

    fun aiControllerFor(world: WorldHandle, playerId: String): AiController? =
        aiSession.aiControllerFor(world, playerId)

    fun registerUnitSkillPolicy(world: WorldHandle, playerId: String, unitTypeId: String, policy: UnitSkillPolicy) =
        aiSession.registerUnitSkillPolicy(world, playerId, unitTypeId, policy)

    fun requestGroupMove(
        actor: String,
        unitIds: Collection<String>,
        click: Position,
        cohortEscort: Boolean = false,
    ): GroupMoveRequest? = subWorldCoordinator.requestGroupMove(actor, unitIds, click, cohortEscort)

    fun submit(action: Action): ActionResult = submitRecorded(action, null)

    internal var recorder: com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder? = null
    internal var isReplayWorld = false
    internal var feedingReplay = false
    internal var advancing = false
    internal val readOnlyInput get() = isReplayWorld && !advancing && !feedingReplay
    internal val externalRecorder get() = if (advancing) null else recorder

    internal fun submitRecorded(action: Action, plan: GroupMoveRequest?): ActionResult {
        if (readOnlyInput) return ActionResult.Rejected(action.actionId, SimulationError("replay-readonly", "Read-only replay"))
        return subWorldCoordinator.submitAction(action, plan).also {
            if (!isClosed) externalRecorder?.submitted(action, plan, it)
            stepDiagnostics?.submitted(action, plan, it)
        }
    }

    fun submitGroupMove(action: MoveAction, plan: GroupMoveRequest): ActionResult = submitRecorded(action, plan)

    fun submitGroupAttackMove(action: AttackMoveAction, plan: GroupMoveRequest): ActionResult = submitRecorded(action, plan)

    fun authorizedNavigationTerrain(
        world: WorldHandle,
        playerId: String,
        movementType: MovementType = MovementType.LAND,
    ): AuthorizedNavigationTerrain = movementPlanning.authorizedNavigationTerrain(world, playerId, movementType)

    internal fun routeRadius(unit: MutableUnit): Double = movementPlanning.routeRadius(unit)

    internal fun sharedFlowTerrainFor(ownerPlayerId: String, map: MapDefinition, movementType: MovementType): PlanningTerrain =
        movementPlanning.sharedFlowTerrainFor(ownerPlayerId, map, movementType)

    internal fun isGroundTargetBlockedForPlayer(
        playerId: String,
        movementType: MovementType,
        column: Int,
        row: Int,
    ): Boolean = movementPlanning.isGroundTargetBlockedForPlayer(playerId, movementType, column, row)

    @JvmName("planningTerrainFor")
    internal fun planningTerrainFor(
        unit: MutableUnit,
        map: MapDefinition,
        movementType: MovementType = UnitLocomotion.movement(unit).type,
    ): PlanningTerrain = movementPlanning.planningTerrainFor(unit, map, movementType)

    internal fun routeOccupancy(unit: MutableUnit, includeMoving: Boolean = false): RouteOccupancy? =
        movementPlanning.routeOccupancy(unit, includeMoving)

    internal fun plannedKnowledgeRevision(unit: MutableUnit): Long = movementPlanning.plannedKnowledgeRevision(unit)

    internal fun plannedBuildingRevision(unit: MutableUnit): Long = movementPlanning.plannedBuildingRevision(unit)

    internal fun resolveBudgetedTacticalRoute(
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
    ): TacticalRouteResolution = movementPlanning.resolveBudgetedTacticalRoute(
        unit, map, actionId, atStep, target, reason, executionStep, start, targetRange, occupancy, occupantIds,
        isRepair, preservedPrefix, preservedSuffix, fallbackFullTarget, budgetOverride, mustCompleteInStep, unreachablePolicy,
    )

    internal fun isCurrentSandboxWorld(handle: WorldHandle): Boolean = !closed && activeWorld === handle

    internal fun validateSandboxSpawn(command: SandboxCommand.Spawn, generation: Long, sequence: Long, targetSubWorldId: String? = null): SimulationError? =
        sandboxCommands.validateSandboxSpawn(command, generation, sequence, targetSubWorldId)

    internal fun advanceSandbox(
        step: Step,
        sandboxCommands: List<Pair<SandboxCommandRequest, SandboxCommand>>,
        materializeObservation: Boolean = true,
    ): Pair<Observation, List<SandboxCommandReceipt>> =
        this.sandboxCommands.advanceSandbox(step, sandboxCommands, materializeObservation)

    internal fun sandboxProjectileEvidence(ids: Set<Long>): List<SandboxProjectileEvidence> =
        sandboxCommands.sandboxProjectileEvidence(ids)

    fun observe(): Observation = observations.observe()

    fun observePlayer(world: WorldHandle, playerId: String): PlayerObservation = observations.observePlayer(world, playerId)

    fun observePostMatchFullMap(world: WorldHandle, viewerPlayerId: String): PlayerObservation =
        observations.observePostMatchFullMap(world, viewerPlayerId)

    /** True iff the active scenario has zero [PlayerControl.LOCAL] seats (pure all-AI offline spectator). */
    val isPureAiSpectatorScenario: Boolean
        get() = observations.isPureAiSpectatorScenario

    fun observeSpectatorFullMap(world: WorldHandle, viewerPlayerId: String? = null): PlayerObservation =
        observations.observeSpectatorFullMap(world, viewerPlayerId)

    fun observeSpectatorScoreboard(world: WorldHandle): List<SpectatorPlayerSummary> =
        observations.observeSpectatorScoreboard(world)

    /** Authoritative net credits-per-second income for a single authorized player. */
    @JvmOverloads
    fun observePlayerIncomePerSecond(
        world: WorldHandle,
        playerId: String,
        viewerPlayerId: String = playerId,
    ): Double = observations.observePlayerIncomePerSecond(world, playerId, viewerPlayerId)

    internal fun projectorCacheHitsForTest(playerId: String): Long = observations.projectorCacheHitsForTest(playerId)

    internal fun projectorFullProjectionsForTest(playerId: String): Long = observations.projectorFullProjectionsForTest(playerId)

    internal fun materializeRetainedSnapshotsBeforeInPlaceMutation() =
        observations.materializeRetainedSnapshotsBeforeInPlaceMutation()

    internal var lastFactoryExitNanos: Long = 0L

    fun advance(step: Step): Observation = advanceInternal(step) {}

    internal fun advanceWithInjectedFailureForTest(step: Step): Observation =
        advanceInternal(step, materializeObservation = true, injectFailureAfterUpdate = true) {}

    internal fun advanceInternal(
        step: Step,
        materializeObservation: Boolean = true,
        injectFailureAfterUpdate: Boolean = false,
        deploy: () -> Unit,
    ): Observation = try {
        checkpointBoundary.advance {
            advancing = true
            try {
                stepRunner.advanceInternal(step, materializeObservation, injectFailureAfterUpdate, deploy)
            } finally {
                advancing = false
            }
        }
    } catch (failure: ModExecutionFailure) {
        close()
        throw failure
    }

    internal val checkpointBoundary = com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointBoundary()

    /** Current-step audio authorization; no historical or source-coordinate query is exposed. */
    fun consumeSounds(world: WorldHandle, playerId: String, listener: SoundListener): AuthorizedSoundBatch {
        checkKnowledgeWorld(world)
        val input = checkNotNull(scenario)
        require(input.players.any { it.playerId == playerId }) { "SOUND_AUDIENCE_INVALID: Unknown match player" }
        val root = checkNotNull(rootScenario)
        val wid = listener.worldId ?: root.defaultWorldId
        val map = root.mapForWorld(wid)
        listener.validate(map.widthTiles.toDouble() * map.tileWidth, map.heightTiles.toDouble() * map.tileHeight)
        return soundAuthority.consume(world, playerId, committedObservation,
            if (listener.worldId != null) listener else listener.copy(worldId = wid))
    }

    private fun initializeInternal(nextScenario: Scenario): InitResult {
        if (!closed) return InitResult.Rejected(SimulationError("already-open", "Close the current world before initializing"))
        try {
            val fields = nextScenario.unitDefinitions.conversionFieldView()
            if (fields !== nextScenario.unitDefinitions) conversionSchemas(fields.values)
        } catch (bad: IllegalArgumentException) {
            return InitResult.Rejected(SimulationError("incompatible-action-fields", bad.message.orEmpty()))
        }
        val error = ScenarioValidation.validate(nextScenario)
        if (error != null) return InitResult.Rejected(error)
        val initialBuildings = if (nextScenario.isMultiWorld) null else try {
            BuildingTerrain.initial(nextScenario)
        } catch (failure: BuildingInitializationException) {
            return InitResult.Rejected(failure.error)
        }
        val initialLedger = nextScenario.economyContract?.let { economy ->
            ProductionLedger.initial(
                economy.initialBalances,
                emptyMap(),
                incomeEnabled = nextScenario.unitDefinitions.values.any { it.income != null || it.modActions != null },
                maintenanceEnabled = nextScenario.maintenanceContract != null ||
                    nextScenario.unitDefinitions.values.any { it.maintenance != null },
            )
        }
        val initialUpgrades = OrdinaryUpgrades.prepare(nextScenario)
        worldGeneration += 1
        stepDiagnostics = null
        recorder = null
        isReplayWorld = false
        activeCandidateRollback = null
        activeWorld = WorldHandle("${nextScenario.scenarioId}:$worldGeneration")
        val normalizedScenario = nextScenario.copy(
            unitDefinitions = Collections.unmodifiableMap(LinkedHashMap(nextScenario.unitDefinitions)),
            players = immutable(nextScenario.players),
            units = immutable(nextScenario.units),
            combatContract = nextScenario.combatContract?.let {
                it.copy(unitObjectIds = Collections.unmodifiableMap(LinkedHashMap(it.unitObjectIds)))
            },
            economyContract = nextScenario.economyContract?.let {
                it.copy(initialBalances = Collections.unmodifiableMap(LinkedHashMap(it.initialBalances)))
            },
            subWorlds = if (nextScenario.subWorlds.isEmpty()) emptyList() else immutable(nextScenario.subWorlds),
        )
        scenario = normalizedScenario
        passageAdmission = PassageAdmission(normalizedScenario.unitDefinitions.values)
        steps.reset()
        steps.current.initCustomResources(normalizedScenario)
        val teamByPlayerId = normalizedScenario.players.associate { it.playerId to (it.teamId ?: it.playerId) }
        val strictHardHull = kinematicsConfig.envelopeMode == EnvelopeMode.STRICT_HARD_HULL
        matchRules.resetCaches()
        worldPrimitives.resetSessionCounters()
        matchRules.initializeMatchRuntime(normalizedScenario)
        steps.current.matchTimeline = PostMatchTimelineTracker.initialize(normalizedScenario, initialLedger)
        aiSession.onWorldInitializing(normalizedScenario)
        stepRunner.clearStepBoardingIndex()
        productionLedger = initialLedger
        ordinaryUpgrades = initialUpgrades
        combatFrame = normalizedScenario.combatContract?.initialFrameCounter ?: -1
        steps.current.actionClock = 0
        nextObjectId = normalizedScenario.combatContract?.nextObjectId ?: 1L
        lastBirthSerial = 0L
        buildingWork = BuildingWork.initial()
        if (normalizedScenario.isMultiWorld) {
            try {
                subWorldCoordinator.initializeMultiWorld(
                    normalized = normalizedScenario,
                    world = checkNotNull(activeWorld),
                    teamByPlayerId = teamByPlayerId,
                    strictHardHull = strictHardHull,
                )
            } catch (failure: BuildingInitializationException) {
                subWorldCoordinator.reset()
                activeWorld = null
                scenario = null
                return InitResult.Rejected(failure.error)
            }
            closed = false
            stepIndex = 0
            steps.current.firstCommittedStep = -1L
            simulationTime = 0.0
            hasAdvanced = false
            revision = 0
            actionIds.clear()
            try {
                PreplacedUnitMaterializer.install(this, normalizedScenario)?.let { close(); return InitResult.Rejected(it) }
                subWorldCoordinator.initializeMultiWorldVisionAndBuildings(world, normalizedScenario.automaticVision)
            } catch (failure: Exception) {
                close()
                throw failure
            }
        } else {
            subWorldCoordinator.installSingleWorld(normalizedScenario)
            steps.current.activeSubWorldId = normalizedScenario.defaultWorldId
            spatialIndex.forceStrictHardHull = strictHardHull
            spatialIndex.teamByPlayerId = teamByPlayerId
            flowFields.flowCostModulator = flowCostModulator
            buildingTerrain = initialBuildings
            val spawnById = normalizedScenario.units.associateBy { it.unitId }
            normalizedScenario.units.sortedBy { it.unitId }.forEach { spawn ->
                UnitRegistration.initial(steps.current, normalizedScenario, spawn)
            }
            units.values.toList().forEach {
                UnitAttachments.initialize(steps.current, normalizedScenario, it, spawnById[it.unitId]?.initialAttachmentOverrides.orEmpty())
            }
            steps.current.populateMap(normalizedScenario)
            missileTargets = if (normalizedScenario.unitDefinitions.values.any { it.combat?.projectile?.missile != null || it.maintenance != null })
                MissileTargetIndex.initial(normalizedScenario.map, orderedUnits()) else null
            closed = false
            stepIndex = 0
            steps.current.firstCommittedStep = -1L
            simulationTime = 0.0
            hasAdvanced = false
            revision = 0
            actionIds.clear()
            PreplacedUnitMaterializer.install(this, normalizedScenario)?.let { close(); return InitResult.Rejected(it) }
            normalizedScenario.automaticVision?.let { rules ->
                try {
                    enableKnowledge(world, rules)
                    matchRules.commitAutomaticKnowledge(checkNotNull(matchRules.prepareAutomaticKnowledge()))
                } catch (failure: Exception) {
                    close()
                    throw failure
                }
            }
            try {
                matchRules.prepareBuildings(automaticVisionSnapshots)?.let { matchRules.commitBuildings(it) }
            } catch (failure: Exception) {
                close()
                throw failure
            }
        }
        aiSession.registerDefaultControllers(world, normalizedScenario)
        return InitResult.Accepted(this)
    }

    internal fun invalidateObservation() {
        revision += 1
        if (!aiSession.markDirtyIfInBatch()) {
            clearLatestObservation()
        }
    }


    internal fun isUnitBoardingFast(unit: MutableUnit): Boolean = stepRunner.isUnitBoardingFast(unit)

    internal fun clearBuilderBlueprintTasks(
        stepState: StepState,
        ownerPlayerId: String,
        removedBlueprintIds: Set<String>,
    ) = fogBridge.clearBuilderBlueprintTasks(stepState, ownerPlayerId, removedBlueprintIds)

    internal fun canEjectFromFactory(unit: MutableUnit): Boolean = stepRunner.canEjectFromFactory(unit)

    internal fun canDisplaceInContact(unit: MutableUnit): Boolean = stepRunner.canDisplaceInContact(unit)

    fun forkForForwardSearch(
        perspectivePlayerId: String,
        searchSeed: Int,
        determinizationHook: ((SearchForkDeterminizationBuilder) -> Unit)? = null,
    ): SimulationContext = FogSafeSearchFork.fork(
        parent = this,
        perspectivePlayerId = perspectivePlayerId,
        searchSeed = searchSeed,
        determinizationHook = determinizationHook,
    )

    internal fun installForkedSearchState(
        forkedScenario: Scenario,
        forkedWorldHandle: WorldHandle,
        forkedState: StepState,
        forkedKnowledgeRules: KnowledgeRules?,
        inheritedTrafficSeparation: Boolean,
        inheritedLocalAvoidancePolicy: LocalAvoidancePolicy?,
        inheritedFlowCostModulator: FlowCostModulator?,
    ) = fogBridge.installForkedSearchState(
        forkedScenario = forkedScenario,
        forkedWorldHandle = forkedWorldHandle,
        forkedState = forkedState,
        forkedKnowledgeRules = forkedKnowledgeRules,
        inheritedTrafficSeparation = inheritedTrafficSeparation,
        inheritedLocalAvoidancePolicy = inheritedLocalAvoidancePolicy,
        inheritedFlowCostModulator = inheritedFlowCostModulator,
    )

    internal fun installForkedLifecycleFields(
        forkedScenario: Scenario,
        forkedWorldHandle: WorldHandle,
        forkedState: StepState,
        forkedKnowledgeRules: KnowledgeRules?,
        inheritedTrafficSeparation: Boolean,
        inheritedLocalAvoidancePolicy: LocalAvoidancePolicy?,
        inheritedFlowCostModulator: FlowCostModulator?,
    ) {
        worldGeneration = 1L
        activeWorld = forkedWorldHandle
        scenario = forkedScenario
        passageAdmission = PassageAdmission(forkedScenario.unitDefinitions.values)
        trafficSeparationEnabled = inheritedTrafficSeparation
        localAvoidancePolicy = inheritedLocalAvoidancePolicy
        flowCostModulator = inheritedFlowCostModulator
        forkedState.flowFields.flowCostModulator = inheritedFlowCostModulator
        forkedState.spatialIndex.forceStrictHardHull = kinematicsConfig.envelopeMode == EnvelopeMode.STRICT_HARD_HULL
        forkedState.spatialIndex.teamByPlayerId =
            forkedScenario.players.associate { it.playerId to (it.teamId ?: it.playerId) }
        if (forkedState.hasAdvanced && forkedState.firstCommittedStep < 0L) {
            forkedState.firstCommittedStep = forkedState.stepIndex
        }
        steps.installState(forkedState)
        val preservedMask = forkedState.playableZoneMask
        subWorldCoordinator.installSingleWorld(forkedScenario)
        if (preservedMask != null) {
            forkedState.playableZoneMask = preservedMask
            subWorldCoordinator.syncViewsWithCurrentState()
        }
        knowledgeRules = forkedKnowledgeRules
        matchRules.resetCaches()
        combat.resetCaches()
        observations.reset()
        actionIds.clear()
        stepRunner.resetTransientState()
        aiSession.onWorldInitializing(forkedScenario)
        closed = false
    }
}

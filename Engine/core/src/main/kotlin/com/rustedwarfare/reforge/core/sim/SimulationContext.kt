package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.UnitSkillPolicy
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MechKind
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import java.util.Collections
import java.util.IdentityHashMap

class SimulationContext internal constructor(
    internal val movePlanningBudgetPerStep: Int = MOVE_PLANNING_WORK_PER_STEP,
    internal val routePreparationBudget: (Long) -> Int = { 8 },
    internal val pathPolicy: ClearanceAStarPolicy = ClearanceAStarPolicy.DEFAULT,
    internal val steeringFaultHook: ((MutableUnit) -> Unit)? = null,
    initialKinematicsConfig: KinematicsExperimentConfig = KinematicsExperimentConfig.DEFAULT,
) {
    private val steps = CandidateSteps()
    internal val currentStepState: StepState get() = steps.current
    private val stepRuntimeAccess: StepRuntimeAccess = object : StepRuntimeAccess {
        override val currentStepState: StepState get() = this@SimulationContext.currentStepState
        override val currentScenario: Scenario? get() = this@SimulationContext.currentScenario
        override val world: WorldHandle get() = this@SimulationContext.world
        override val knowledgeRules: KnowledgeRules? get() = this@SimulationContext.knowledgeRules
        override val steeringFaultHook: ((MutableUnit) -> Unit)? get() = this@SimulationContext.steeringFaultHook
        override val currentRecordingStepIndex: Long get() = this@SimulationContext.currentRecordingStepIndex
        override fun allocateObjectId(): Long = this@SimulationContext.allocateObjectId()
        override fun orderedUnits(): Collection<MutableUnit> = this@SimulationContext.orderedUnits()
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
    internal val aiSession = AiSessionHost(this)
    internal val observations = WorldObservationBuilder(this)
    internal val movementPlanning = MovementPlanningCoordinator(this)
    internal val blueprintScheduler = BlueprintWorkScheduler(this)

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
            spatialIndex.forceStrictHardHull = config.envelopeMode == EnvelopeMode.STRICT_HARD_HULL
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

    private fun activeShardedAvoidanceSolver(): DeterministicShardedAvoidanceSolver? {
        val threads = kinematicsConfig.avoidanceThreads.coerceAtLeast(1)
        if (threads <= 1 && localAvoidancePolicy == null) return null
        val targetThreads = threads.coerceAtMost(DeterministicShardedAvoidanceSolver.MAX_SOLVER_THREADS)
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

    private val soundAuthority = SoundAuthority()
    private var activeWorld: WorldHandle? = null
    internal val activeWorldOrNull: WorldHandle? get() = activeWorld
    val world: WorldHandle get() = checkNotNull(activeWorld) { "Simulation is closed" }
    private var scenario: Scenario? = null
    internal val currentScenario: Scenario? get() = scenario
    private var passageAdmission: PassageAdmission? = null
    @get:JvmName("getUnits")
    internal val units: MutableMap<String, MutableUnit>
        get() = steps.current.units
    internal val projectiles: MutableList<MutableProjectile>
        get() = steps.current.projectiles
    internal var combatFrame: Int
        get() = steps.current.combatFrame
        private set(value) { steps.current.combatFrame = value }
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
    internal var latestObservation: Observation?
        get() = steps.current.latestObservation
        private set(value) { steps.current.latestObservation = value }
    internal var committedObservation: Observation?
        get() = steps.current.committedObservation
        private set(value) { steps.current.committedObservation = value }
    internal fun setLatestObservation(value: Observation?) { latestObservation = value }
    internal fun clearLatestObservation() { latestObservation = null }
    internal fun setCommittedObservation(value: Observation?) { committedObservation = value }
    internal val scheduledActions: MutableList<Action>
        get() = steps.current.scheduledActions
    internal val actionIds = mutableSetOf<String>()
    internal val actionResultOwners: IdentityHashMap<ActionResult, String>
        get() = steps.current.actionResultOwners
    internal val playerActionRevisions: MutableMap<String, Long>
        get() = steps.current.playerActionRevisions
    private var stepBoardingIndexActive: Boolean = false
    private var stepHasAnyLoadTask: Boolean = false
    private val stepLoadActorsByTargetId = HashMap<String, MutableList<MutableUnit>>()
    private val stepUnitIterationScratch = ArrayList<MutableUnit>(256)
    private var stepUnitIterationScratchInUse: Boolean = false
    private var activePoseUnit: MutableUnit? = null
    private var activePoseScenario: Scenario? = null
    private val sharedAcceptsHeight: (Double) -> Boolean = { height ->
        val u = checkNotNull(activePoseUnit)
        val sc = checkNotNull(activePoseScenario)
        val allowed = UnitContact.canChangeHeight(u, height, spatialIndex, sc.map, buildingTerrain)
        if (!allowed) {
            val blocked = Event("movement-blocked", u.unitId)
            if (blocked !in pendingEvents) pendingEvents += blocked
        }
        allowed
    }
    private val sharedAcceptsSurfacingOrHeight: (Double) -> Boolean = { height ->
        val u = checkNotNull(activePoseUnit)
        val sc = checkNotNull(activePoseScenario)
        val allowed = BuoyantDepenetration.canSurfaceAndDepenetrate(
            u, height, units, spatialIndex, sc.map, buildingTerrain,
        )
        if (!allowed) {
            val blocked = Event("movement-blocked", u.unitId)
            if (blocked !in pendingEvents) pendingEvents += blocked
        }
        allowed
    }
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
    fun enableKnowledge(world: WorldHandle, rules: KnowledgeRules) {
        checkKnowledgeWorld(world)
        if (knowledgeStores != null) throw KnowledgeException("already-enabled", "Knowledge is already enabled for this world")
        val currentScenario = checkNotNull(scenario)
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
            knowledgeStores = pending
            knowledgeRules = rules
            committed = true
        } finally {
            if (!committed) pending.values.forEach { it.close() }
        }
    }

    fun acceptVisibleTerrain(world: WorldHandle, playerId: String, visibleTerrain: List<VisibleTerrainCell>) {
        checkKnowledgeWorld(world)
        val stores = knowledgeStores ?: throw KnowledgeException("not-enabled", "Knowledge is not enabled")
        val store = stores[playerId] ?: throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        if (automaticVisionSnapshots != null) throw KnowledgeException("automatic-vision", "Automatic vision owns terrain projection")
        if (knowledgeRules?.pathSource != PathInformationSource.PLAYER_KNOWLEDGE) {
            store.accept(world, visibleTerrain)
            recheckPlayerBlueprintsAndWrecks(
                state = steps.current,
                input = checkNotNull(scenario),
                playerId = playerId,
                knowledge = store.snapshot(world),
                authorizedBuildings = buildingKnowledge[playerId],
                emitInvalidateObservation = true,
            )
            return
        }
        val before = store.snapshot(world)
        store.accept(world, visibleTerrain)
        val after = store.snapshot(world)
        val input = checkNotNull(scenario)
        val groundTypes = input.unitDefinitions.values.flatMap(UnitLocomotion::routeTypes)
            .filter { it != MovementType.LAND && it != MovementType.AIR }.distinct()
        for (row in 0 until after.height) for (column in 0 until after.width) {
            if ((!before.planningBlocked(column, row) && after.planningBlocked(column, row)) ||
                groundTypes.any { type ->
                    !before.movementBlocked(column, row, type, input.map.tileSets) &&
                        after.movementBlocked(column, row, type, input.map.tileSets)
                }
            ) {
                pendingKnowledgeDiscoveries.getOrPut(playerId) { linkedMapOf() }[column to row] = after.revision
            }
        }
        recheckPlayerBlueprintsAndWrecks(
            state = steps.current,
            input = input,
            playerId = playerId,
            knowledge = after,
            authorizedBuildings = buildingKnowledge[playerId],
            emitInvalidateObservation = true,
        )
    }

    fun knowledgeSnapshot(world: WorldHandle, playerId: String): KnowledgeSnapshot {
        checkKnowledgeWorld(world)
        val stores = knowledgeStores ?: throw KnowledgeException("not-enabled", "Knowledge is not enabled")
        val store = stores[playerId] ?: throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        return store.snapshot(world)
    }

    fun visionSnapshot(world: WorldHandle, playerId: String): VisionSnapshot {
        checkKnowledgeWorld(world)
        val snapshots = automaticVisionSnapshots ?: throw KnowledgeException("not-enabled", "Automatic vision is not enabled")
        return snapshots[playerId] ?: throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
    }

    internal fun checkKnowledgeWorld(world: WorldHandle) {
        if (closed) throw KnowledgeException("closed", "Simulation is closed")
        if (world !== activeWorld) throw KnowledgeException("stale-world", "Knowledge access belongs to a different world")
    }


    fun close(): CloseResult {
        if (closed) return CloseResult.AlreadyClosed
        closed = true
        shardedAvoidanceSolver?.close()
        shardedAvoidanceSolver = null
        knowledgeStores?.values?.forEach { it.close() }
        knowledgeRules = null
        activeWorld = null
        this.scenario = null
        passageAdmission = null
        matchRules.resetCaches()
        combat.resetCaches()
        steps.reset()
        actionIds.clear()
        observations.reset()
        aiSession.onWorldClosed()
        clearStepBoardingIndex()
        stepUnitIterationScratch.clear()
        stepUnitIterationScratchInUse = false
        activePoseUnit = null
        activePoseScenario = null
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
    ): GroupMoveRequest? = commands.requestGroupMove(actor, unitIds, click, cohortEscort)

    fun submit(action: Action): ActionResult = commands.submit(action, null)

    fun submitGroupMove(action: MoveAction, plan: GroupMoveRequest): ActionResult = commands.submit(action, plan)

    fun submitGroupAttackMove(action: AttackMoveAction, plan: GroupMoveRequest): ActionResult = commands.submit(action, plan)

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

    internal fun validateSandboxSpawn(command: SandboxCommand.Spawn, generation: Long, sequence: Long): SimulationError? =
        sandboxCommands.validateSandboxSpawn(command, generation, sequence)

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

    /** Authoritative net credits-per-second income for a single authorized player (`ENG-TEST015-002`). */
    fun observePlayerIncomePerSecond(world: WorldHandle, playerId: String): Double =
        observations.observePlayerIncomePerSecond(world, playerId)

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
    ): Observation {
        check(!closed) { "Simulation is closed" }
        val currentScenario = checkNotNull(scenario)
        require(step.stepIndex >= 0 && (!hasAdvanced || step.stepIndex > stepIndex)) {
            "stepIndex must strictly increase from $stepIndex: ${step.stepIndex}"
        }
        FixedSimTick.validate(step, currentScenario.timeModel)
        aiSession.runRegisteredAiControllers(step.stepIndex)
        require(scheduledActions.none { checkNotNull(it.atStep) < step.stepIndex }) {
            "advance cannot skip a scheduled action step"
        }
        val actions = scheduledActions.filter { it.atStep == step.stepIndex }
        val prof = hotspotCollector
        var stagedBuildingsForCache: BuildingCommit? = null
        val obs = steps.advance(
            currentScenario,
            step,
            actions,
            { index, time, nextRevision -> observations.makeObservation(index, time, true, nextRevision) },
            materializeObservation = materializeObservation,
            worldId = "${currentScenario.scenarioId}:$worldGeneration",
            profiler = prof,
        ) { candidate ->
            activeAdvancingStepIndex = step.stepIndex
            try {
            var phaseMark = if (prof != null) System.nanoTime() else 0L
            combatFrame += 1
            steps.current.actionClock = (steps.current.actionClock.toFloat() + step.delta.toFloat() * 16.666666f).toInt()
            deploy()
            buildingWork = buildingWork.advanceClock(step.delta)
            actions.forEach { act ->
                val grp = steps.current.scheduledActionGroups.remove(act)
                commands.applyAction(act, step.stepIndex, grp)
            }
            if (prof != null) {
                val now = System.nanoTime()
                prof.addNanos(SimHotspotStage.SIM_COMBAT, now - phaseMark)
                phaseMark = now
            }
            val wallDue = sharedWallRepairDue(candidate.state.units.values, step.stepIndex)
            val needsGateWork = candidate.state.gateWorkDeferred
            val stepBudgetLimit = movePlanningBudgetPerStep
            val reserve = if (needsGateWork || wallDue) stepBudgetLimit / 4 else 0
            val planningBudget = PathWorkBudget(stepBudgetLimit - reserve)
            val planningSlices = candidate.state.planningWorkDiagnostics?.let { mutableListOf<PlanningWorkSlice>() }
            val stepTacticalBudget = PathWorkBudget(stepBudgetLimit)
            movementPlanning.activeStepPlanningBudget = stepTacticalBudget
            movementPlanning.activeStepPlanningSlices = planningSlices
            refreshStepBoardingIndex()
            try {
                val serveLandingsFirst = candidate.state.landingsShortOfBudget &&
                    !candidate.state.movePlanning.hasPendingFastLaneOrders()
                candidate.state.landingsShortOfBudget = false
                if (serveLandingsFirst) {
                    val landingBudget = PathWorkBudget(planningBudget.limit / 4)
                    movementPlanning.advanceSharedLandings(currentScenario.map, landingBudget, planningSlices)
                    check(planningBudget.take(landingBudget.used))
                }
                val p2UsedFirstPass = candidate.state.movePlanning.advance(
                    pathPolicy,
                    planningBudget,
                    { request, repair -> movementPlanning.movePlanningInput(currentScenario.map, request, repair, step.delta) },
                    { member, repair, occupants, plan ->
                        movementPlanning.publishMove(member, repair, occupants, plan, step.stepIndex)
                        units[member.action.unitId]?.let(candidate.state.landingOccupancy::update)
                    },
                    planningSlices,
                    liveUnitCount = { units.size },
                    executionStep = step.stepIndex,
                )
                if (!serveLandingsFirst) movementPlanning.advanceSharedLandings(currentScenario.map, planningBudget, planningSlices)
                if (planningBudget.used > 0) stepTacticalBudget.take(planningBudget.used)
                movementPlanning.drainCompletedRepairTacticalRoutes(currentScenario.map, step.stepIndex)
                for (unit in orderedUnits()) {
                    if (unit.alive && unit.carriedBy == null && unit.tasks.firstOrNull()?.kind == UnitTaskKind.PATROL) {
                        combat.retainedPatrolTarget(unit)
                    }
                }
                movementPlanning.replanForKnowledge(currentScenario.map, step.stepIndex)
                movementPlanning.repairInvalidConnections(currentScenario.map, step.stepIndex)
                val extraSync = (stepTacticalBudget.used - planningBudget.used).coerceAtLeast(0)
                if (extraSync > 0) planningBudget.take(minOf(extraSync, planningBudget.remaining))
                if (!planningBudget.exhausted && candidate.state.movePlanning.hasPendingRepairs()) {
                    val beforeSecondPass = planningBudget.used
                    candidate.state.movePlanning.advance(
                        pathPolicy,
                        planningBudget,
                        { request, repair -> movementPlanning.movePlanningInput(currentScenario.map, request, repair, step.delta) },
                        { member, repair, occupants, plan ->
                            movementPlanning.publishMove(member, repair, occupants, plan, step.stepIndex)
                            units[member.action.unitId]?.let(candidate.state.landingOccupancy::update)
                        },
                        planningSlices,
                        liveUnitCount = { units.size },
                        executionStep = step.stepIndex,
                        rotateQueues = false,
                        p2BudgetAlreadyUsed = p2UsedFirstPass,
                    )
                    val secondDelta = planningBudget.used - beforeSecondPass
                    if (secondDelta > 0) stepTacticalBudget.take(minOf(secondDelta, stepTacticalBudget.remaining))
                    movementPlanning.drainCompletedRepairTacticalRoutes(currentScenario.map, step.stepIndex)
                }
                val remaining = (stepBudgetLimit - stepTacticalBudget.used).coerceAtLeast(0)
                val orderedForStep = orderedUnits()
                val hasUnitLoopTacticalDemand = orderedForStep.any { u ->
                    u.alive && u.carriedBy == null && (
                        u.attackCommand != null ||
                            u.tacticalCombatTargetId != null ||
                            (u.birthRemaining > 0f && u.birthRemaining <= 1f && u.moveTarget != null) ||
                            (u.tasks.firstOrNull()?.kind.let { k ->
                                k == UnitTaskKind.BUILD || k == UnitTaskKind.CONSTRUCT || k == UnitTaskKind.RECLAIM ||
                                    k == UnitTaskKind.PATROL || k == UnitTaskKind.ATTACK || k == UnitTaskKind.ATTACK_MOVE ||
                                    k == UnitTaskKind.GUARD || k == UnitTaskKind.UNLOAD ||
                                    k == UnitTaskKind.LOAD_INTO || k == UnitTaskKind.LOAD_UP
                            } && (u.moveTarget == null || u.pathPoints.isEmpty()))
                        )
                }
                val backgroundSlack = if (hasUnitLoopTacticalDemand) {
                    val p0Reserve = minOf(remaining, maxOf(8, stepBudgetLimit * 3 / 4))
                    (remaining - p0Reserve).coerceAtLeast(0)
                } else remaining
                val gateBudget = PathWorkBudget(if (wallDue) backgroundSlack / 2 else backgroundSlack)
                val survey = candidate.state.driverPassages
                val passageWaiting = checkNotNull(passageAdmission).waitingUnits(
                    orderedForStep,
                    spatialIndex,
                    step,
                    { unit, type -> planningTerrainFor(unit, currentScenario.map, type) },
                    movementPlanning::knowsRouteOccupant,
                    survey,
                    gateBudget,
                    entranceTracker = candidate.state.passageTracker,
                )
                candidate.state.gateWorkDeferred = survey.shortOfBudget
                val repairBudget = PathWorkBudget((backgroundSlack - gateBudget.used).coerceAtLeast(0))
                val seaDepartureWaiting = FactoryExit.waitingNativeSeaDepartures(currentScenario.map, units)
                val repairSlicesStart = planningSlices?.size ?: 0
                movementPlanning.recoverStalledMoves(currentScenario.map, step.stepIndex, passageWaiting, seaDepartureWaiting, repairBudget)
                val localWork = gateBudget.used + repairBudget.used
                if (localWork > 0) {
                    stepTacticalBudget.take(minOf(localWork, stepTacticalBudget.remaining))
                    val tacticalRepairWork = if (planningSlices != null) {
                        (repairSlicesStart until planningSlices.size).sumOf { planningSlices[it].workUnits }
                    } else 0
                    val summaryLocalWork = (localWork - tacticalRepairWork).coerceAtLeast(0)
                    if (summaryLocalWork > 0) {
                        planningSlices?.add(
                            PlanningWorkSlice(
                                emptyList(), PathSearchReason.ROUTE_REPAIR,
                                summaryLocalWork, !survey.shortOfBudget && !repairBudget.exhausted, false,
                            ),
                        )
                    }
                }
                movementPlanning.prepareRouteSuccessors(currentScenario.map, step.stepIndex, candidate.routeContinuationSamples)
                if (prof != null) {
                    val now = System.nanoTime()
                    prof.addNanos(SimHotspotStage.NAV_PLAN, now - phaseMark)
                    phaseMark = now
                }
                val activeOwners = combat.beginStepOwnerBounds(units.values)
                spatialIndex.forceStrictHardHull = kinematicsConfig.envelopeMode == EnvelopeMode.STRICT_HARD_HULL
                spatialIndex.beginStep(canDisplace = ::canDisplaceInContact)
                if (prof != null) {
                    val now = System.nanoTime()
                    prof.addNanos(SimHotspotStage.SIM_CONTACT, now - phaseMark)
                    phaseMark = now
                }
                if (trafficSeparationEnabled && candidate.state.flowFields.activeFieldCount() > 0) {
                    val mapCells = currentScenario.map.widthTiles.toLong() * currentScenario.map.heightTiles.toLong()
                    val p1Budget = maxOf(if (mapCells > 16_384L) 1024 else 2048, stepBudgetLimit)
                    val shadowBudget = if (mapCells > 16_384L) 256 else p1Budget
                    candidate.state.flowFields.advanceP1Budget(
                        units = orderedUnits(),
                        spatialIndex = spatialIndex,
                        terrainLookup = { u, mt -> sharedFlowTerrainFor(u.ownerPlayerId, currentScenario.map, mt) },
                        stepIndex = step.stepIndex,
                        maxExpansions = p1Budget,
                        shadowMaxExpansions = shadowBudget,
                        enableGateCongestion = kinematicsConfig.enableFlowGateCongestion,
                        movementHost = movementPlanning.movementHost,
                    )
                    val diagList = candidate.state.pathDiagnostics
                    if (diagList != null) {
                        val rebuilt = candidate.state.flowFields.drainTerrainRebuildDiagnostics()
                        for ((ownerId, goalPos) in rebuilt) {
                            val rep = orderedUnits().firstOrNull { it.ownerPlayerId == ownerId && it.moveTarget != null }
                            diagList += PathSearchSample(
                                rep?.originMoveId ?: "flow-replan:${step.stepIndex}",
                                rep?.unitId ?: ownerId,
                                rep?.originAtStep,
                                knowledgeStores != null && knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE,
                                PathSearchOutcome.FOUND, 0L, 0L, 1L, 0L, 0L, 0L, 0L, 0L, 0L, 1,
                                reason = PathSearchReason.KNOWLEDGE_REPLAN, executionStep = step.stepIndex,
                                searchTarget = goalPos, searchStart = rep?.position ?: goalPos,
                            )
                        }
                    }
                }
                if (trafficSeparationEnabled && candidate.state.pendingFlowStart.isNotEmpty()) {
                    var fastStartedUnits: ArrayList<MutableUnit>? = null
                    val pendingIds = candidate.state.pendingFlowStart.toList()
                    for (uid in pendingIds) {
                        val u = units[uid]
                        if (u == null || !u.alive || u.carriedBy != null || u.attachment != null || u.moveTarget != null) {
                            candidate.state.pendingFlowStart.remove(uid)
                            continue
                        }
                        val lm = u.landingMember
                        val headTask = u.tasks.firstOrNull()
                        if (lm == null || lm.parked || lm.claimed != null ||
                            headTask == null ||
                            (!headTask.kind.isPointMarch && headTask.motionContract?.isSharedCluster != true) ||
                            (headTask.kind == UnitTaskKind.ATTACK_MOVE && u.tacticalCombatTargetId != null)
                        ) {
                            candidate.state.pendingFlowStart.remove(uid)
                            continue
                        }
                        val uTerrain = planningTerrainFor(u, currentScenario.map)
                        val field = candidate.state.flowFields.fieldForUnit(u, uTerrain)
                        val matchesGroupGoal = headTask.target == lm.group.click ||
                            (field != null && field.goalWasNearestFallback && headTask.target == field.effectiveGoalWorld)
                        if (!matchesGroupGoal) {
                            candidate.state.pendingFlowStart.remove(uid)
                            continue
                        }
                        if (field == null) {
                            candidate.state.pendingFlowStart.remove(uid)
                            candidate.state.movePlanning.enqueue(
                                MoveAction(
                                    headTask.actionId, u.ownerPlayerId, u.unitId, lm.group.click, world, headTask.atStep,
                                    cohortEscort = lm.group.traversalMode == TraversalMode.COHORT_ESCORT,
                                ),
                                selectionSize = lm.group.members.size,
                            )
                        } else if (candidate.state.flowFields.hasValidGuidanceFor(u, uTerrain)) {
                            candidate.state.pendingFlowStart.remove(uid)
                            val effectiveTarget = if (field.goalWasNearestFallback) field.effectiveGoalWorld else lm.group.click
                            if (field.goalWasNearestFallback && headTask.target != effectiveTarget) {
                                u.taskQueue = u.taskQueue.replaceHead(headTask.copy(target = effectiveTarget))
                            }
                            val flowContract = headTask.motionContract
                                ?: MotionContract.sharedCluster(lm.group.click, traversalMode = lm.group.traversalMode)
                            u.updateNavigation {
                                it.bindCommandTarget(
                                    target = effectiveTarget,
                                    originMoveId = headTask.actionId,
                                    originAtStep = headTask.atStep,
                                    contract = flowContract,
                                    followsManeuverRoute = false,
                                    nearestMoveTarget = if (field.goalWasNearestFallback) lm.group.click else it.nearestMoveTarget,
                                    nearestMoveIsGroup = if (field.goalWasNearestFallback) true else it.nearestMoveIsGroup,
                                    nearTargetTime = 0.0,
                                )
                            }
                            u.adoptRoute(
                                listOf(effectiveTarget),
                                commands.logicalRouteTarget(u, effectiveTarget),
                                plannedKnowledgeRevision(u),
                                plannedBuildingRevision(u),
                            )
                            candidate.state.landingOccupancy.update(u)
                            pendingEvents += Event("movement-started", u.unitId)
                            val started = fastStartedUnits ?: ArrayList<MutableUnit>(16).also { fastStartedUnits = it }
                            started.add(u)
                        } else if (candidate.state.flowFields.isUnreachableInCompletedField(u, uTerrain)) {
                            candidate.state.pendingFlowStart.remove(uid)
                            candidate.state.movePlanning.enqueue(
                                MoveAction(
                                    headTask.actionId, u.ownerPlayerId, u.unitId, lm.group.click, world, headTask.atStep,
                                    cohortEscort = lm.group.traversalMode == TraversalMode.COHORT_ESCORT,
                                ),
                                selectionSize = lm.group.members.size,
                            )
                        }
                    }
                    val startedList = fastStartedUnits
                    if (startedList != null) {
                        if (prof != null) {
                            val now = System.nanoTime()
                            prof.addNanos(SimHotspotStage.NAV_FLOW, now - phaseMark)
                            phaseMark = now
                        }
                        spatialIndex.refreshFrozenUnits(startedList, canDisplace = ::canDisplaceInContact)
                        if (prof != null) {
                            val now = System.nanoTime()
                            prof.addNanos(SimHotspotStage.SIM_CONTACT, now - phaseMark)
                            phaseMark = now
                        }
                    }
                }
                if (prof != null) {
                    val now = System.nanoTime()
                    prof.addNanos(SimHotspotStage.NAV_FLOW, now - phaseMark)
                    phaseMark = now
                }
                val loopTimers = if (prof != null) LongArray(2) else null
                blueprintScheduler.scheduleStep(currentScenario, step.stepIndex)
                val hasMultipleAliveOwners = hasHostileOwnerPair(activeOwners, currentScenario.players)
                val reuseIterScratch = !stepUnitIterationScratchInUse
                val stepUnitsSnapshot: List<MutableUnit> = if (reuseIterScratch) {
                    stepUnitIterationScratchInUse = true
                    stepUnitIterationScratch.clear()
                    stepUnitIterationScratch.addAll(orderedUnits())
                    stepUnitIterationScratch
                } else {
                    orderedUnits().toList()
                }
                val activeSolver = activeShardedAvoidanceSolver()
                val buildingChangedForPhasing = steps.current.buildingTerrain !== spatialIndex.lastPhasingRefreshBuildingGrid
                spatialIndex.lastPhasingRefreshBuildingGrid = steps.current.buildingTerrain
                // Pre-warm shared landing pools uniformly across 1T/4T/8T before any unit moves
                // so read-only preSolveStep sees identical pools without mutating StepState.
                for (ui in 0 until stepUnitsSnapshot.size) {
                    val u = stepUnitsSnapshot[ui]
                    val lm = u.landingMember ?: continue
                    if (u.alive && u.moveTarget != null && u.nearestMoveTarget == null) {
                        movementPlanning.landingSitesFor(lm.group, currentScenario.map)
                    }
                }
                try {
                    if (activeSolver != null) {
                        val preSolveT0 = if (loopTimers != null) System.nanoTime() else 0L
                        activeSolver.preSolveStep(
                            host = movementPlanning.movementHost,
                            units = stepUnitsSnapshot,
                            map = currentScenario.map,
                            delta = step.delta,
                            executionStep = step.stepIndex,
                            translations = candidate.translations,
                            passageWaiting = passageWaiting,
                            departureWaiting = seaDepartureWaiting,
                        )
                        if (preSolveT0 != 0L && loopTimers != null) {
                            loopTimers[1] += (System.nanoTime() - preSolveT0).coerceAtLeast(0L)
                        }
                    }
                    for (ui in 0 until stepUnitsSnapshot.size) {
                        advanceSingleUnitInStep(
                            unit = stepUnitsSnapshot[ui],
                            currentScenario = currentScenario,
                            step = step,
                            candidate = candidate,
                            passageWaiting = passageWaiting,
                            seaDepartureWaiting = seaDepartureWaiting,
                            hasMultipleAliveOwners = hasMultipleAliveOwners,
                            buildingChangedForPhasing = buildingChangedForPhasing,
                            loopTimers = loopTimers,
                        )
                    }
                } finally {
                    activeSolver?.clearStepBuffer()
                    if (reuseIterScratch) {
                        stepUnitIterationScratch.clear()
                        stepUnitIterationScratchInUse = false
                    }
                }
                val ejT0 = if (prof != null) System.nanoTime() else 0L
                FactoryExit.applyCentrifugalFactoryEjection(
                    map = currentScenario.map,
                    buildingTerrain = steps.current.buildingTerrain,
                    spatialIndex = spatialIndex,
                    orderedUnits = orderedUnits(),
                    units = units,
                    delta = step.delta,
                    stepIndex = step.stepIndex,
                    canEjectInside = ::canEjectFromFactory,
                    canDisplace = ::canDisplaceInContact,
                ) { relocated ->
                    spatialIndex.relocate(relocated)
                    if (relocated.attachmentIds.isNotEmpty()) {
                        for (cid in relocated.attachmentIds.values) {
                            val child = units[cid] ?: continue
                            val slot = child.attachment?.slot ?: continue
                            UnitAttachments.synchronize(relocated, child, slot)
                            spatialIndex.relocate(child)
                        }
                    }
                    candidate.state.landingOccupancy.update(relocated)
                }
                if (prof != null) {
                    lastFactoryExitNanos = (System.nanoTime() - ejT0).coerceAtLeast(0L)
                }
                PostArrivalSoftHullRelaxation.relaxStep(
                    host = movementPlanning.movementHost,
                    orderedUnits = orderedUnits(),
                    units = units,
                    map = currentScenario.map,
                    collisionMap = steps.current.buildingTerrain?.collisionMap ?: currentScenario.map,
                    hasBuildingTerrain = steps.current.buildingTerrain != null,
                    spatialIndex = spatialIndex,
                    translations = candidate.translations,
                    delta = step.delta,
                ) { relocated ->
                    spatialIndex.relocate(relocated)
                    if (relocated.attachmentIds.isNotEmpty()) {
                        for (cid in relocated.attachmentIds.values) {
                            val child = units[cid] ?: continue
                            val slot = child.attachment?.slot ?: continue
                            UnitAttachments.synchronize(relocated, child, slot)
                            spatialIndex.relocate(child)
                        }
                    }
                    candidate.state.landingOccupancy.update(relocated)
                    combat.expandStepOwnerBounds(relocated.ownerPlayerId, relocated.position)
                }
                val unitPlanNanos = loopTimers?.get(0) ?: 0L
                val unitAvoidNanos = loopTimers?.get(1) ?: 0L
                combat.updateProjectiles(step.delta, candidate.stepStartNextObjectId)
                for (parent in orderedUnits()) {
                    val pending = parent.spiderBlink ?: continue
                    if (parent.alive && !parent.reclaimed && parent.carriedBy == null && pending.queuedAt < step.stepIndex) {
                        val authMap = steps.current.buildingTerrain?.collisionMap ?: currentScenario.map
                        AttachmentBlink.advanceParent(steps.current, parent, pending, authMap)
                        if (parent.factoryExitPhasing) {
                            BuildingOverlapEscape.refreshFactoryExitPhasing(
                                currentScenario.map, steps.current.buildingTerrain, units, parent, spatialIndex,
                            )
                        }
                    }
                }
                UnitAttachments.settleLifecycle(steps.current, currentScenario)
                missileTargets = missileTargets?.refresh(orderedUnits())
                matchRules.evaluateStepRules(step.stepIndex, candidate.state.simulationTime + step.delta)
                BattlefieldWreckRules.pruneWrecks(steps.current, step.stepIndex)
                if (planningSlices != null) {
                    candidate.planningWorkSample = PlanningWorkSample(
                        step.stepIndex,
                        stepBudgetLimit,
                        stepTacticalBudget.used,
                        Collections.unmodifiableList(planningSlices),
                    )
                }
                if (prof != null) {
                    val now = System.nanoTime()
                    val loopTotal = (now - phaseMark).coerceAtLeast(0L)
                    prof.addNanos(SimHotspotStage.NAV_PLAN, unitPlanNanos)
                    prof.addNanos(SimHotspotStage.NAV_AVOID, unitAvoidNanos)
                    prof.addNanos(SimHotspotStage.SIM_COMBAT, (loopTotal - unitPlanNanos - unitAvoidNanos).coerceAtLeast(0L))
                    phaseMark = now
                }
                val stagedKnowledge = matchRules.prepareAutomaticKnowledge()
                candidate.stageKnowledge(stagedKnowledge)
                val stagedBld = matchRules.prepareBuildings(candidate.vision)
                stagedBuildingsForCache = stagedBld
                candidate.stageBuildings(stagedBld)
                invalidateBlueprintsAndWrecksOnFogReveal(candidate, stagedKnowledge, stagedBld, currentScenario)
                if (prof != null) {
                    prof.addNanos(SimHotspotStage.SIM_VISION, System.nanoTime() - phaseMark)
                }
                if (injectFailureAfterUpdate) throw IllegalStateException("Injected candidate step failure")
            } finally {
                clearStepBoardingIndex()
                combat.endStepOwnerBounds()
                movementPlanning.activeStepPlanningBudget = null
                movementPlanning.activeStepPlanningSlices = null
            }
            } finally {
                activeAdvancingStepIndex = null
            }
        }
        matchRules.updateBuildingCachesAfterCommit(stagedBuildingsForCache)
        return obs
    }

    private fun advanceSingleUnitInStep(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        candidate: CandidateStep,
        passageWaiting: Set<String>,
        seaDepartureWaiting: Set<String>,
        hasMultipleAliveOwners: Boolean,
        buildingChangedForPhasing: Boolean,
        loopTimers: LongArray?,
    ) {
        val attachment = unit.attachment
        if (attachment != null) {
            if (!unit.alive) return
            val parent = units[attachment.parentId]?.takeIf { it.alive && it.carriedBy == null && !it.reclaimed } ?: return
            if (parent.deathPending && attachment.slot.number in parent.attachmentOffsets) return
            UnitAttachments.synchronize(parent, unit, attachment.slot)
            spatialIndex.relocate(unit)
            if (BuildingWork.isReady(unit)) {
                combat.updatePointDefense(unit, step.delta)
                combat.updateProjectileInterception(unit, currentScenario)
            }
            UnitAttachments.advance(steps.current, currentScenario, parent, unit, step.delta.toFloat())
            if (BuildingWork.isReady(unit)) {
                AttachmentBlink.finishSlot(steps.current, step, parent, unit)
                if (unit.definition.attachmentModule?.interception != null)
                    AttachmentInterceptor.advance(steps.current, unit, step.delta.toFloat())
                matchRules.advanceIncome(unit, step.delta.toFloat())
                UnitAttachments.advanceAutomatic(steps.current, currentScenario, parent, unit, step.delta.toFloat())
                val preferredTarget = units[parent.attackCommand?.targetUnitId ?: parent.tacticalCombatTargetId ?: parent.primaryCombatTargetId]
                combat.updateWeapon(unit, step.delta, preferredTarget, hasAnyHostileOnMap = hasMultipleAliveOwners)
                combat.advanceWeaponCooldown(unit, step.delta)
                combat.regenerateHealth(unit, step.delta.toFloat())
            }
            return
        }
        if (unit.deathPending) {
            unit.deathPending = false
            combat.processDeath(unit)
        }
        if (!unit.alive) {
            unit.factoryExitPhasing = false
            AmphibiousJetMotion.advanceCorpse(unit, currentScenario.map, step.delta)
            WaterBody.advanceCorpse(unit, currentScenario.map, step.delta)
            HoverMotion.advanceCorpse(unit, currentScenario.map, step.delta)
            Transport.advanceCorpse(unit, currentScenario.map, step.delta)
            val corpseCargo = unit.transportState?.passengerIds
            NautilusMotion.advanceCorpse(unit, units, currentScenario.map, step.delta)
            if (corpseCargo != null && unit.transportState?.passengerIds.isNullOrEmpty()) {
                for (cid in corpseCargo) {
                    units[cid]?.let { passenger ->
                        spatialIndex.relocate(passenger)
                        combat.expandStepOwnerBounds(passenger.ownerPlayerId, passenger.position)
                    }
                }
            }
            AaBeamGunship.advanceCorpse(unit, currentScenario.map, step.delta)
            return
        }
        if (unit.carriedBy != null) {
            unit.factoryExitPhasing = false
            return
        }
        val mvTypeForPhasing = UnitLocomotion.movement(unit).type
        if (unit.factoryExitPhasing && (buildingChangedForPhasing || unit.reclaimed ||
                unit.definition.building != null ||
                mvTypeForPhasing == MovementType.NONE || mvTypeForPhasing == MovementType.AIR ||
                unit.spiderBlink != null ||
                CustomUnitActions.movementLocked(unit, matchRules.unitActionHead(unit)) ||
                (unit.producerId != null && units[unit.producerId]?.alive != true))
        ) {
            BuildingOverlapEscape.refreshFactoryExitPhasing(
                currentScenario.map, steps.current.buildingTerrain, units, unit, spatialIndex,
            )
        }
        val hBeforeFall = unit.height
        UnitAttachments.advanceOpeningFall(unit, step.delta.toFloat())
        if (unit.height != hBeforeFall) spatialIndex.relocate(unit)
        if (unit.definition.energy?.dieOnZero == true && !unit.exhibitionKeepAlive && BuildingWork.isReady(unit)) {
            WeaponEnergy.advance(unit, step.delta)
            if (unit.energy <= 0f) {
                unit.health = 0.0
                combat.processDeath(unit)
                return
            }
        }
        UnitShield.advance(unit, step.delta.toFloat())
        val hBeforeBunker = unit.height
        Bunker.advanceHeight(unit, step.delta)
        if (unit.height != hBeforeBunker) spatialIndex.relocate(unit)
        if (unit.combat == null) MechBody.advance(unit, step.delta)
        val previousRequest = unit.beginMovementStep()
        val headKind = unit.headTask?.kind
        val constructionActivity = (unit.definition.builder != null || unit.definition.maintenance != null) &&
            (headKind == UnitTaskKind.BUILD || headKind == UnitTaskKind.CONSTRUCT || headKind == UnitTaskKind.RECLAIM)
        if (unit.birthRemaining > 0f) {
            unit.birthRemaining = maxOf(0f, unit.birthRemaining - 1f)
            if (unit.birthRemaining == 0f) {
                spatialIndex.lastRelaxDelta = Double.NaN
                if (headKind == UnitTaskKind.PATROL || headKind == UnitTaskKind.GUARD || headKind == UnitTaskKind.UNLOAD ||
                    headKind == UnitTaskKind.BUILD || headKind == UnitTaskKind.CONSTRUCT || headKind == UnitTaskKind.RECLAIM
                ) unit.cancelRoute()
                else commands.resumeProductionRoute(unit, currentScenario.map, step.stepIndex)
            }
        }
        val loading = Transport.advanceLoading(unit, units)
        loading?.event?.let { pendingEvents += it }
        loading?.boardedUnitId?.let { id ->
            commands.cancelBoardedMove(id)
            units[id]?.let(spatialIndex::relocate)
        }
        loading?.approach?.let { target ->
            unit.requestMovement(target)
            val endpoint = unit.moveTarget
            if (endpoint == null || ScreenPlane.distanceSquared(endpoint, target) >= 441.0 || unit.pathPoints.isEmpty()) {
                val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                val loadTask = unit.tasks.first()
                val res = resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = currentScenario.map,
                    actionId = loadTask.actionId,
                    atStep = loadTask.atStep,
                    target = target,
                    reason = PathSearchReason.USER_MOVE,
                    executionStep = step.stepIndex,
                    targetRange = 21.0,
                    isRepair = false,
                )
                if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                when (res) {
                    TacticalRouteResolution.Pending -> Unit
                    is TacticalRouteResolution.Unreachable -> unit.cancelRoute()
                    is TacticalRouteResolution.Ready -> {
                        val loadEnd = res.points.last()
                        val loadContract = loadTask.motionContract ?: MotionContract.rangeApproach(
                            center = target,
                            range = 21.0,
                            tracksRouteStall = false,
                            enableLocalAvoidance = false,
                            isBoardingApproach = true,
                        )
                        unit.updateNavigation {
                            it.bindCommandTarget(
                                target = loadEnd,
                                originMoveId = loadTask.actionId,
                                originAtStep = loadTask.atStep,
                                contract = loadContract,
                            )
                        }
                        unit.adoptRoute(res.points, loadEnd, plannedKnowledgeRevision(unit), plannedBuildingRevision(unit))
                    }
                }
            }
        }
        if (unit.carriedBy != null) {
            unit.factoryExitPhasing = false
            return
        }
        unit.snapshotDispatchWindow()
        if ((unit.definition.builder != null || unit.definition.maintenance != null) && BuildingWork.isReady(unit)) {
            val planT0 = if (loopTimers != null && constructionActivity) System.nanoTime() else 0L
            matchRules.updateConstruction(unit, currentScenario, step)
            if (planT0 != 0L && loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
        }
        if (unit.definition.maintenance != null || unit.definition.authoredMaintenance != null || unit.definition.builder != null) {
            buildingWork.advanceAutomatic(unit, currentScenario, step.delta) {
                checkNotNull(missileTargets).repairCandidates(
                    unit.position.x.toFloat(),
                    unit.position.y.toFloat(),
                    BuildingWork.automaticRange(unit),
                    units,
                )
            }
        }
        val factoryWork = unit.definition.production != null
        val factoryActionAtHead = factoryWork && matchRules.unitActionHead(unit) != null
        if (factoryWork && !factoryActionAtHead && BuildingWork.isReady(unit)) {
            if (checkNotNull(productionLedger).upgradeAtHead(unit.unitId)) matchRules.advanceUpgrade(unit)
            else matchRules.advanceProduction(unit, currentScenario)
            if (unit.autoUpgradeChain.isNotEmpty()) matchRules.advanceAutoUpgradeChain(unit)
        }
        val economicBuilding = unit.definition.income != null && unit.definition.construction != null
        if (economicBuilding && BuildingWork.isReady(unit)) {
            matchRules.advanceUpgrade(unit)
            if (unit.autoUpgradeChain.isNotEmpty()) matchRules.advanceAutoUpgradeChain(unit)
        }
        if (unit.definition.income != null && BuildingWork.isReady(unit)) matchRules.advanceIncome(unit, step.delta.toFloat())
        if (!constructionActivity) {
            tacticalTasks.advanceTacticalTasks(unit, currentScenario, step, candidate, previousRequest, loopTimers)
        }
        val fourLegged = unit.definition.mech?.kind == MechKind.FOUR_LEGGED
        commands.advanceUnitQueuedMoveHandoff(unit, currentScenario, step, candidate, loopTimers)
        val trackAvoid = loopTimers != null && unit.definition.movement.type != MovementType.NONE &&
            (unit.moveTarget != null || unit.speed != 0.0 || unit.angularVelocity != 0.0 ||
                unit.definition.movement.type == MovementType.AIR || unit.definition.movement.hover != null ||
                unit.definition.groundHeight != null || unit.definition.amphibiousJet != null ||
                unit.transportState != null)
        val holdShowcasePose = unit.exhibitionPedestal || unit.immortalTarget || unit.exhibitionHoldPosition
        if (fourLegged && !holdShowcasePose) {
            val avoidT0 = if (trackAvoid) System.nanoTime() else 0L
            movementPlanning.updateUnit(
                unit,
                currentScenario.map,
                step.delta,
                step.stepIndex,
                candidate,
                passageWaiting = unit.unitId in passageWaiting,
                departureWaiting = unit.unitId in seaDepartureWaiting,
            )
            if (avoidT0 != 0L && loopTimers != null) loopTimers[1] += (System.nanoTime() - avoidT0).coerceAtLeast(0L)
        }
        val blinkCooldown = unit.blinkCooldownUntil
        val actionForm = unit.definition
        val actionLayerBefore = UnitContact.layer(unit)
        val actionHeightBefore = unit.height
        if (BuildingWork.isReady(unit)) {
            combat.updateWeapon(unit, step.delta, hasAnyHostileOnMap = hasMultipleAliveOwners)
            if (unit.definition.nuclearSilo != null) NuclearOrdnance.advance(unit, step.delta)?.let { work ->
                pendingEvents += Event("unit-action-completed", unit.unitId)
                if (work.action == OrdnanceAction.LAUNCH) {
                    val id = allocateObjectId()
                    val shot = NuclearOrdnance.projectile(unit, work, id)
                    combat.registerProjectile(shot)
                    pendingProjectileEvents += ProjectileEventObservation("born", combat.projectileObservation(shot))
                    pendingEvents += Event("projectile-fired", unit.unitId)
                    steps.current.pendingSoundTriggers += SoundTriggerObservation("reforge:events/nuke-launch", shot.position, .27f)
                }
            }
            combat.updatePointDefense(unit, step.delta)
            combat.updateProjectileInterception(unit, currentScenario)
            if (unit.definition.energy?.dieOnZero != true && unit.definition.energy != null) WeaponEnergy.advance(unit, step.delta)
            if (actionForm.customActions != null) {
                val queueBeforeAction = matchRules.unitActionQueue(unit)
                val actionCompleted = (!factoryWork || factoryActionAtHead) && matchRules.withUnitActionQueue(unit) {
                    CustomUnitActions.advanceQueue(
                        unit,
                        currentScenario.unitDefinitions,
                        step.delta,
                        steps.current.actionClock,
                        steps.current,
                        currentScenario.map,
                    ) { launch, target ->
                        combat.launchScoutPayload(unit, launch.turretName, target, launch.payloadUnitTypeId)
                    }
                }
                if (actionCompleted) pendingEvents += Event("unit-action-completed", unit.unitId)
                if (actionForm !== unit.definition) {
                    spatialIndex.relocate(unit)
                    if (unit.factoryExitPhasing) {
                        BuildingOverlapEscape.refreshFactoryExitPhasing(
                            currentScenario.map, steps.current.buildingTerrain, units, unit, spatialIndex,
                        )
                    }
                    if (actionLayerBefore == ContactLayer.SUBMERGED && UnitContact.layer(unit) == ContactLayer.SURFACE) {
                        val posBeforeDepen = unit.position
                        if (!BuoyantDepenetration.depenetrateOnSurface(unit, units, spatialIndex, currentScenario.map, buildingTerrain)) {
                            unit.height = actionHeightBefore
                            spatialIndex.relocate(unit)
                            val blocked = Event("movement-blocked", unit.unitId)
                            if (blocked !in pendingEvents) pendingEvents += blocked
                        } else if (unit.position != posBeforeDepen) {
                            combat.expandStepOwnerBounds(unit.ownerPlayerId, unit.position)
                        }
                    }
                    productionLedger = CustomUnitActions.reconcilePostConversion(
                        unit, actionForm, currentScenario.unitDefinitions, queueBeforeAction, actionCompleted, productionLedger)
                }
                CustomUnitActions.constrain(unit, step.delta, matchRules.unitActionHead(unit))
            }
        }
        val avoidPoseT0 = if (trackAvoid) System.nanoTime() else 0L
        if (unit.definition.blink != null && unit.blinkCooldownUntil > blinkCooldown) {
            if (unit.factoryExitPhasing) {
                BuildingOverlapEscape.refreshFactoryExitPhasing(
                    currentScenario.map, steps.current.buildingTerrain, units, unit, spatialIndex,
                )
            }
            combat.expandStepOwnerBounds(unit.ownerPlayerId, unit.position)
            commands.resumeProductionRoute(unit, currentScenario.map, step.stepIndex)
        } else if (!fourLegged && !holdShowcasePose) {
            movementPlanning.updateUnit(
                unit,
                currentScenario.map,
                step.delta,
                step.stepIndex,
                candidate,
                passageWaiting = unit.unitId in passageWaiting,
                departureWaiting = unit.unitId in seaDepartureWaiting,
            )
        }
        advanceUnitPosesAndPostWork(unit, currentScenario, step, economicBuilding, factoryWork, avoidPoseT0, loopTimers)
    }

    private fun advanceUnitPosesAndPostWork(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        economicBuilding: Boolean,
        factoryWork: Boolean,
        avoidPoseT0: Long,
        loopTimers: LongArray?,
    ) {
        val prevPoseUnit = activePoseUnit
        val prevPoseScenario = activePoseScenario
        val posBeforePose = unit.position
        val heightBeforePose = unit.height
        val carriedBeforePose = unit.carriedBy
        activePoseUnit = unit
        activePoseScenario = currentScenario
        try {
            val freezeVerticalPose = unit.exhibitionPedestal || unit.immortalTarget
            val passengersBeforeUnload = unit.transportState?.passengerIds
            if (!unit.exhibitionPedestal && (!unit.immortalTarget || unit.definition.movement.type == MovementType.AIR)) {
                FlightMotion.advancePose(unit, currentScenario.map, step.delta, sharedAcceptsHeight)
            }
            if (!freezeVerticalPose) {
                NautilusMotion.advance(unit, step.delta, sharedAcceptsSurfacingOrHeight)
            }
            Transport.refreshTerrain(unit, currentScenario.map)
            if (unit.definition.effectiveWaterLandSpeed != null ||
                unit.transportState != null ||
                unit.definition.movement.type == MovementType.OVER_CLIFF_WATER ||
                unit.amphibiousState != null
            ) {
                unit.overLiquid = currentScenario.map.isLiquid(
                    MapBounds.cell(unit.position.x, currentScenario.map.tileWidth, currentScenario.map.widthTiles),
                    MapBounds.cell(unit.position.y, currentScenario.map.tileHeight, currentScenario.map.heightTiles),
                )
            }
            if (!freezeVerticalPose) {
                pendingEvents += Transport.advance(unit, units, currentScenario.map, step.delta, sharedAcceptsHeight)
            }
            if (passengersBeforeUnload != null) {
                val remaining = unit.transportState?.passengerIds.orEmpty()
                if (remaining.size < passengersBeforeUnload.size) {
                    for (pid in passengersBeforeUnload) {
                        if (pid !in remaining) {
                            val unloaded = units[pid]
                            if (unloaded != null) {
                                spatialIndex.relocate(unloaded)
                                combat.expandStepOwnerBounds(unloaded.ownerPlayerId, unloaded.position)
                                if (unloaded.nativeTransportPlacement) {
                                    steps.current.hasVisibilityMetadataUnits = true
                                }
                                for (cid in unloaded.attachmentIds.values) {
                                    units[cid]?.let { child ->
                                        spatialIndex.relocate(child)
                                        combat.expandStepOwnerBounds(child.ownerPlayerId, child.position)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (!unit.exhibitionPedestal && (unit.transportState == null || unit.definition.transport == TransportProfile.AUTHORED))
                HoverMotion.advancePose(unit, step.delta)
            if (!freezeVerticalPose && SubmarineMotion.advance(unit, step.delta, sharedAcceptsSurfacingOrHeight, currentScenario.map))
                pendingEvents += Event("submarine-threshold-crossed", unit.unitId)
            if (!freezeVerticalPose && AmphibiousJetMotion.advance(unit, currentScenario.map, step.delta, sharedAcceptsHeight))
                pendingEvents += Event("amphibious-threshold-crossed", unit.unitId)
        } finally {
            activePoseUnit = prevPoseUnit
            activePoseScenario = prevPoseScenario
        }
        if (unit.position != posBeforePose || unit.height != heightBeforePose || unit.carriedBy != carriedBeforePose) {
            spatialIndex.relocate(unit)
        }
        if (!unit.exhibitionPedestal) {
            MechGait.advance(unit, step.delta)
            MechMotion.requireFinitePose(unit)
        }
        unit.finishMovementRequest()
        if (avoidPoseT0 != 0L && loopTimers != null) loopTimers[1] += (System.nanoTime() - avoidPoseT0).coerceAtLeast(0L)
        if (BuildingWork.isReady(unit) && !unit.exhibitionPedestal) {
            combat.advanceWeaponCooldown(unit, step.delta)
            if (!economicBuilding && !factoryWork && !unit.immortalTarget) {
                if (unit.definition.upgrades != null) matchRules.advanceUpgrade(unit)
                if (unit.autoUpgradeChain.isNotEmpty()) matchRules.advanceAutoUpgradeChain(unit)
            }
            val beforeAutomatic = unit.definition
            if (beforeAutomatic.customActions != null && !unit.exhibitionKeepAlive && !unit.immortalTarget) {
                val autoQueueBefore = matchRules.unitActionQueue(unit)
                if (matchRules.withUnitActionQueue(unit) {
                        CustomUnitActions.advanceAutomatic(unit, currentScenario.unitDefinitions, currentScenario.map, step.delta)
                    }
                ) {
                    if (beforeAutomatic !== unit.definition) {
                        spatialIndex.relocate(unit)
                        if (unit.factoryExitPhasing) {
                            BuildingOverlapEscape.refreshFactoryExitPhasing(
                                currentScenario.map, steps.current.buildingTerrain, units, unit, spatialIndex,
                            )
                        }
                        productionLedger = CustomUnitActions.reconcilePostConversion(
                            unit, beforeAutomatic, currentScenario.unitDefinitions, autoQueueBefore, false, productionLedger)
                    }
                    pendingEvents += Event("unit-action-automatic", unit.unitId)
                }
            }
            combat.regenerateHealth(unit, step.delta.toFloat())
        }
    }


    /** Current-step audio authorization; no historical or source-coordinate query is exposed. */
    fun consumeSounds(world: WorldHandle, playerId: String, listener: SoundListener): AuthorizedSoundBatch {
        checkKnowledgeWorld(world)
        val input = checkNotNull(scenario)
        require(input.players.any { it.playerId == playerId }) { "SOUND_AUDIENCE_INVALID: Unknown match player" }
        listener.validate(
            input.map.widthTiles.toDouble() * input.map.tileWidth,
            input.map.heightTiles.toDouble() * input.map.tileHeight,
        )
        return soundAuthority.consume(world, playerId, committedObservation, listener)
    }

    private fun initializeInternal(nextScenario: Scenario): InitResult {
        if (!closed) return InitResult.Rejected(SimulationError("already-open", "Close the current world before initializing"))
        val error = ScenarioValidation.validate(nextScenario)
        if (error != null) return InitResult.Rejected(error)
        val initialBuildings = try {
            BuildingTerrain.initial(nextScenario)
        } catch (failure: BuildingInitializationException) {
            return InitResult.Rejected(failure.error)
        }
        val initialLedger = nextScenario.economyContract?.let { economy ->
            ProductionLedger.initial(
                economy.initialBalances,
                emptyMap(),
                incomeEnabled = nextScenario.unitDefinitions.values.any { it.income != null },
                maintenanceEnabled = nextScenario.maintenanceContract != null ||
                    nextScenario.unitDefinitions.values.any { it.maintenance != null },
            )
        }
        val initialUpgrades = OrdinaryUpgrades.prepare(nextScenario)
        worldGeneration += 1
        activeWorld = WorldHandle("${nextScenario.scenarioId}:$worldGeneration")
        scenario = nextScenario.copy(
            unitDefinitions = Collections.unmodifiableMap(LinkedHashMap(nextScenario.unitDefinitions)),
            players = immutable(nextScenario.players),
            units = immutable(nextScenario.units),
            combatContract = nextScenario.combatContract?.let {
                it.copy(unitObjectIds = Collections.unmodifiableMap(LinkedHashMap(it.unitObjectIds)))
            },
            economyContract = nextScenario.economyContract?.let {
                it.copy(initialBalances = Collections.unmodifiableMap(LinkedHashMap(it.initialBalances)))
            },
        )
        passageAdmission = PassageAdmission(nextScenario.unitDefinitions.values)
        steps.reset()
        spatialIndex.forceStrictHardHull = kinematicsConfig.envelopeMode == EnvelopeMode.STRICT_HARD_HULL
        spatialIndex.teamByPlayerId = nextScenario.players.associate { it.playerId to (it.teamId ?: it.playerId) }
        flowFields.flowCostModulator = flowCostModulator
        matchRules.resetCaches()
        matchRules.initializeMatchRuntime(nextScenario)
        aiSession.onWorldInitializing(nextScenario)
        clearStepBoardingIndex()
        productionLedger = initialLedger
        ordinaryUpgrades = initialUpgrades
        buildingTerrain = initialBuildings
        combatFrame = nextScenario.combatContract?.initialFrameCounter ?: -1
        steps.current.actionClock = 0
        nextObjectId = nextScenario.combatContract?.nextObjectId ?: 1L
        lastBirthSerial = 0L
        buildingWork = BuildingWork.initial()
        val spawnById = nextScenario.units.associateBy { it.unitId }
        nextScenario.units.sortedBy { it.unitId }.forEach { spawn ->
            UnitRegistration.initial(steps.current, nextScenario, spawn)
        }
        units.values.toList().forEach {
            UnitAttachments.initialize(steps.current, nextScenario, it, spawnById[it.unitId]?.initialAttachmentOverrides.orEmpty())
        }
        missileTargets = if (nextScenario.unitDefinitions.values.any { it.combat?.projectile?.missile != null || it.maintenance != null })
            MissileTargetIndex.initial(nextScenario.map, orderedUnits()) else null
        closed = false
        stepIndex = 0
        simulationTime = 0.0
        hasAdvanced = false
        revision = 0
        actionIds.clear()
        nextScenario.automaticVision?.let { rules ->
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
        aiSession.registerDefaultControllers(world, nextScenario)
        return InitResult.Accepted(this)
    }

    internal fun invalidateObservation() {
        revision += 1
        if (!aiSession.markDirtyIfInBatch()) {
            latestObservation = null
        }
    }


    private fun hasHostileOwnerPair(aliveOwners: Set<String>, players: List<Player>): Boolean {
        if (aliveOwners.size <= 1) return false
        var firstOwner: String? = null
        var firstTeam: String? = null
        for (ownerId in aliveOwners) {
            var ownerTeam: String? = null
            for (i in 0 until players.size) {
                val p = players[i]
                if (p.playerId == ownerId) {
                    ownerTeam = p.teamId
                    break
                }
            }
            if (firstOwner == null) {
                firstOwner = ownerId
                firstTeam = ownerTeam
            } else if (firstTeam == null || ownerTeam == null || firstTeam != ownerTeam) {
                return true
            }
        }
        return false
    }

    private fun refreshStepBoardingIndex() {
        stepLoadActorsByTargetId.clear()
        stepHasAnyLoadTask = false
        for (actor in units.values) {
            if (!actor.alive || actor.carriedBy != null) continue
            val tasks = actor.tasks
            if (tasks.isEmpty()) continue
            for (i in 0 until tasks.size) {
                val task = tasks[i]
                if (task.kind != UnitTaskKind.LOAD_INTO && task.kind != UnitTaskKind.LOAD_UP) continue
                val targetId = task.targetUnitId ?: continue
                stepHasAnyLoadTask = true
                val bucket = stepLoadActorsByTargetId.getOrPut(targetId) { ArrayList(2) }
                if (actor !in bucket) {
                    bucket.add(actor)
                }
            }
        }
        stepBoardingIndexActive = true
    }

    private fun clearStepBoardingIndex() {
        stepBoardingIndexActive = false
        stepHasAnyLoadTask = false
        stepLoadActorsByTargetId.clear()
    }

    internal fun isUnitBoardingFast(unit: MutableUnit): Boolean {
        if (!stepBoardingIndexActive) {
            return Transport.isBoarding(unit, units)
        }
        if (!stepHasAnyLoadTask) return false
        val ownHead = unit.headTask
        if (ownHead != null && (ownHead.kind == UnitTaskKind.LOAD_INTO || ownHead.kind == UnitTaskKind.LOAD_UP)) {
            val ownTarget = ownHead.targetUnitId?.let { units[it] }
            if (ownTarget != null && Transport.canBoardNow(unit, ownTarget, units)) {
                return true
            }
        }
        val actorsTargetingUnit = stepLoadActorsByTargetId[unit.unitId]
        if (actorsTargetingUnit != null) {
            for (i in 0 until actorsTargetingUnit.size) {
                val actor = actorsTargetingUnit[i]
                if (actor !== unit && Transport.canBoardNow(actor, unit, units)) {
                    return true
                }
            }
        }
        return false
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

    private fun invalidateBlueprintsAndWrecksOnFogReveal(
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
        val activeWorldHandle = checkNotNull(activeWorld)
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

    private fun recheckPlayerBlueprintsAndWrecks(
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
                    materializeRetainedSnapshotsBeforeInPlaceMutation()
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
                    materializeRetainedSnapshotsBeforeInPlaceMutation()
                }
                val (nextLog, _) = state.destroyedBuildingLog.removeByIds(playerId, toRemove)
                state.destroyedBuildingLog = nextLog
                anyMutated = true
            }
        }
        if (emitInvalidateObservation && anyMutated) {
            invalidateObservation()
        }
    }

    internal fun canEjectFromFactory(unit: MutableUnit): Boolean {
        val movement = UnitLocomotion.movement(unit)
        return unit.birthRemaining == 0f &&
            BuildingWork.isReady(unit) && movement.moveSpeed > 0.0 && movement.type != MovementType.NONE &&
            !unit.constructionWorking && unit.spiderBlink == null &&
            !CustomUnitActions.movementLocked(unit, matchRules.unitActionHead(unit)) &&
            unit.transportState?.unloading != true &&
            !isUnitBoardingFast(unit)
    }

    internal fun canDisplaceInContact(unit: MutableUnit): Boolean =
        !unit.holdPosition && canEjectFromFactory(unit)

    /**
     * Creates an independent, fog-safe headless forward-search clone rooted at [perspectivePlayerId]'s
     * authorized information set (`ADR-024 §2.4` / `ENG-P027-008`).
     *
     * All enemy units outside effective vision, unrevealed submerged enemy submarines, unseen enemy
     * buildings, hidden enemy credits/production queues/blueprints/wrecks/stats, visible-enemy
     * private internals, and authoritative global counters & PRNG seed are physically scrubbed and
     * replaced with a deterministic search state bound to [searchSeed]. Mutating or stepping the
     * returned clone never affects this world.
     *
     * **Note on [MatchWinMode.STANDARD] / [MatchWinMode.ELIMINATION]**: if all hostile survival
     * pivots/units are concealed in fog and no hypothesized enemy structures are supplied via
     * [determinizationHook], stepping the scrubbed clone will immediately eliminate the hidden
     * opponent on step 1. Imperfect-information search callers (e.g. IS-MCTS / RHEA) operating under
     * non-sandbox win rules should sample hypothesized enemy bases in fog via [determinizationHook].
     */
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
        steps.installState(forkedState)
        knowledgeRules = forkedKnowledgeRules
        matchRules.resetCaches()
        combat.resetCaches()
        observations.reset()
        actionIds.clear()
        clearStepBoardingIndex()
        aiSession.onWorldInitializing(forkedScenario)
        closed = false
        if (forkedScenario.automaticVision != null && forkedState.knowledgeStores != null) {
            matchRules.prepareAutomaticKnowledge()?.let { matchRules.commitAutomaticKnowledge(it) }
        }
        matchRules.prepareBuildings(automaticVisionSnapshots)?.let { matchRules.commitBuildings(it) }
        aiSession.registerDefaultControllers(forkedWorldHandle, forkedScenario)
    }

}

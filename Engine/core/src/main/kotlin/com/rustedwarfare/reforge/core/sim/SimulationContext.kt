package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.ai.AiMatchRulesSummary
import com.rustedwarfare.reforge.core.ai.AiSeatSummary
import com.rustedwarfare.reforge.core.ai.NoOpAiController
import com.rustedwarfare.reforge.core.ai.UnitSkillPolicy
import com.rustedwarfare.reforge.core.content.AiUnitIntrospection
import com.rustedwarfare.reforge.core.content.BomberRules
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MechKind
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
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
) {
    private val steps = CandidateSteps()
    internal val currentStepState: StepState get() = steps.current
    internal val matchRules = MatchRuleEngine(this)
    internal val combat = CombatSimulation(this)
    internal val commands = CommandExecution(this)

    internal var trafficSeparationEnabled = true
    internal val trafficSeparationInterventions: Long get() = steps.current.separationInterventions
    var materializedObservationCount: Long = 0L
        private set
    internal var planningTerrainCacheHits: Long = 0L
        private set
    internal var planningTerrainCacheMisses: Long = 0L
        private set

    internal fun resetPlanningTerrainCacheStats() {
        planningTerrainCacheHits = 0L
        planningTerrainCacheMisses = 0L
    }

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
    internal val scheduledActions: MutableList<Action>
        get() = steps.current.scheduledActions
    internal val actionIds = mutableSetOf<String>()
    internal val actionResultOwners: IdentityHashMap<ActionResult, String>
        get() = steps.current.actionResultOwners
    internal val playerActionRevisions: MutableMap<String, Long>
        get() = steps.current.playerActionRevisions
    private val playerObservationProjectors = mutableMapOf<String, PlayerObservationProjector>()
    private val aiControllers = linkedMapOf<String, AiController>()
    private val unitSkillPoliciesByPlayer = linkedMapOf<String, LinkedHashMap<String, UnitSkillPolicy>>()
    private var aiActionSequence: Long = 0L
    private var aiStaticIntrospections: Map<String, AiUnitIntrospection> = emptyMap()
    private var aiInitialSpawnPointsByPlayer: Map<String, List<Position>> = emptyMap()
    private var inAiBatchSubmission: Boolean = false
    private var aiBatchDirtiedObservation: Boolean = false
    private var stepBoardingIndexActive: Boolean = false
    private var stepHasAnyLoadTask: Boolean = false
    private val stepLoadActorsByTargetId = HashMap<String, MutableList<MutableUnit>>()
    private val noFogPlanning get() = steps.current.noFogPlanning
    private val playerPlanning get() = steps.current.playerPlanning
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
    private var activeStepPlanningBudget: PathWorkBudget? = null
    private var activeStepPlanningSlices: MutableList<PlanningWorkSlice>? = null
    var hotspotCollector: SimHotspotCollector? = null
    val liveUnitCountForProfiler: Int get() = units.values.count { it.alive }
    val activeFlowFieldCountForProfiler: Int get() = steps.current.flowFields.activeSubscriberFieldCount()
    val cachedFlowFieldCountForProfiler: Int get() = steps.current.flowFields.activeFieldCount()

    // Initial IDs precede the reserved production keys; births append in creation order.
    // Public observation sorting is separate from deterministic gameplay traversal.
    internal fun orderedUnits(): Collection<MutableUnit> = units.values

    /**
     * Pre-computes immutable Chebyshev clearance & gate-throat topology masks for the active map's
     * ground/hover navigation terrains during match loading so the player's first group move does
     * not incur a one-time lazy build stall on large maps (ENG-P017-011).
     */
    fun prewarmNavigationTerrains() {
        val input = scenario ?: return
        val localPlayerId = input.players.firstOrNull { it.control == PlayerControl.LOCAL }?.playerId
            ?: input.players.firstOrNull()?.playerId
            ?: return
        for (mt in arrayOf(MovementType.LAND, MovementType.HOVER)) {
            val terrain = sharedFlowTerrainFor(localPlayerId, input.map, mt)
            terrain.clearanceField()
            terrain.gateThroatMask()
            terrain.isConnected(0, 0, 0, 0, 1)
        }
    }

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
        private const val MOVE_PLANNING_WORK_PER_STEP = 512
        private const val FAST_STALL_TICKS = 12L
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

        fun initialize(scenario: Scenario): InitResult = SimulationContext().initializeInternal(scenario)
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

    private fun checkKnowledgeWorld(world: WorldHandle) {
        if (closed) throw KnowledgeException("closed", "Simulation is closed")
        if (world !== activeWorld) throw KnowledgeException("stale-world", "Knowledge access belongs to a different world")
    }

    fun close(): CloseResult {
        if (closed) return CloseResult.AlreadyClosed
        closed = true
        knowledgeStores?.values?.forEach { it.close() }
        knowledgeRules = null
        activeWorld = null
        this.scenario = null
        passageAdmission = null
        matchRules.resetCaches()
        steps.reset()
        actionIds.clear()
        playerObservationProjectors.clear()
        aiControllers.values.forEach { runCatching { it.onMatchEnd() } }
        aiControllers.clear()
        unitSkillPoliciesByPlayer.clear()
        aiActionSequence = 0L
        aiStaticIntrospections = emptyMap()
        aiInitialSpawnPointsByPlayer = emptyMap()
        inAiBatchSubmission = false
        aiBatchDirtiedObservation = false
        clearStepBoardingIndex()
        return CloseResult.Closed
    }

    /**
     * Registers or replaces the pluggable [AiController] for a declared [PlayerControl.AI] seat.
     * Never exposes [SimulationContext] or [MapDefinition] to the controller.
     */
    fun registerAiController(world: WorldHandle, playerId: String, controller: AiController) {
        checkKnowledgeWorld(world)
        val input = checkNotNull(scenario)
        val player = input.players.firstOrNull { it.playerId == playerId }
            ?: throw IllegalArgumentException("Unknown player '$playerId'")
        require(player.control == PlayerControl.AI) {
            "AiController can only be registered on a PlayerControl.AI seat ('$playerId' is ${player.control})"
        }
        aiControllers[playerId]?.takeIf { it !== controller }?.onMatchEnd()
        aiControllers[playerId] = controller
        controller.onMatchStart(createAiMatchContext(world, input, player))
    }

    fun aiControllerFor(world: WorldHandle, playerId: String): AiController? {
        checkKnowledgeWorld(world)
        return aiControllers[playerId]
    }

    /** Registers an optional per-unit-type [UnitSkillPolicy] for a declared [PlayerControl.AI] seat. */
    fun registerUnitSkillPolicy(world: WorldHandle, playerId: String, unitTypeId: String, policy: UnitSkillPolicy) {
        checkKnowledgeWorld(world)
        val input = checkNotNull(scenario)
        val player = input.players.firstOrNull { it.playerId == playerId }
            ?: throw IllegalArgumentException("Unknown player '$playerId'")
        require(player.control == PlayerControl.AI) {
            "UnitSkillPolicy can only be registered on a PlayerControl.AI seat ('$playerId' is ${player.control})"
        }
        unitSkillPoliciesByPlayer.getOrPut(playerId) { linkedMapOf() }[unitTypeId] = policy
    }

    private fun createAiMatchContext(world: WorldHandle, input: Scenario, player: Player): AiMatchContext {
        val pid = player.playerId
        val seats = input.players
            .filter { MatchRuleEngine.isParticipantPlayer(it) }
            .map { AiSeatSummary(it.playerId, it.teamId, it.control) }
        val rulesSummary = AiMatchRulesSummary(
            winMode = input.matchRulesContract?.winMode ?: MatchWinMode.SANDBOX,
            noNukes = !input.nukesEnabled,
            incomeMultiplier = input.matchRulesContract?.incomeMultiplier ?: 1.0f,
            startingCredits = input.economyContract?.initialBalances?.get(pid) ?: 0L,
            mapWidthTiles = input.map.widthTiles,
            mapHeightTiles = input.map.heightTiles,
            tileWidth = input.map.tileWidth,
            tileHeight = input.map.tileHeight,
        )
        return AiMatchContext(
            playerId = pid,
            teamId = player.teamId,
            seats = seats,
            initialSpawnPointsByPlayer = aiInitialSpawnPointsByPlayer,
            unitDefinitions = input.unitDefinitions,
            unitIntrospections = aiStaticIntrospections,
            random = createDeterministicAiRandom(input, pid),
            rules = rulesSummary,
            navigationTerrainLookup = { movementType ->
                checkKnowledgeWorld(world)
                val currentInput = checkNotNull(scenario)
                IsolatedAiNavigationTerrain(sharedFlowTerrainFor(pid, currentInput.map, movementType))
            },
        )
    }

    private class IsolatedAiNavigationTerrain(
        private val delegate: AuthorizedNavigationTerrain,
    ) : AuthorizedNavigationTerrain by delegate

    private fun createDeterministicAiRandom(input: Scenario, playerId: String): kotlin.random.Random {
        val baseSeed = input.combatContract?.worldSeed?.toLong() ?: fnv1a64(input.scenarioId)
        val combined = baseSeed xor (fnv1a64(playerId) * -7046029254386353131L)
        return kotlin.random.Random(splitMix64(combined))
    }

    private fun fnv1a64(text: String): Long {
        var h = -3750763034362895579L
        for (i in 0 until text.length) {
            h = h xor text[i].code.toLong()
            h *= 1099511628211L
        }
        return h
    }

    private fun splitMix64(value: Long): Long {
        var z = value + -7046029254386353131L
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    private fun computeInitialSpawnPointsByPlayer(input: Scenario): Map<String, List<Position>> {
        val participantPlayers = input.players.filter { MatchRuleEngine.isParticipantPlayer(it) }
        val clusterRadiusSq = 160.0 * 160.0
        val out = LinkedHashMap<String, List<Position>>(participantPlayers.size)
        for ((seatIdx, player) in participantPlayers.withIndex()) {
            val pid = player.playerId
            val seatSpawns = input.units.filter { it.ownerPlayerId == pid }
            val candidatePositions: List<Position> = if (seatSpawns.isNotEmpty()) {
                seatSpawns.sortedWith(
                    compareBy<UnitSpawn> { spawn ->
                        val def = input.unitDefinitions[spawn.typeId]
                        when {
                            def?.building != null && def.production != null -> 0
                            def?.building != null -> 1
                            def?.builder != null -> 2
                            else -> 3
                        }
                    }.thenBy { it.unitId },
                ).map { it.position }
            } else {
                val parsedZeroBased = pid.removePrefix("p").toIntOrNull()?.minus(1)?.takeIf { it >= 0 }
                val primaryTag = (parsedZeroBased ?: seatIdx).toString()
                val matched = input.map.startingUnits.filter { it.team == primaryTag }.ifEmpty {
                    val fallbackTag = seatIdx.toString()
                    if (fallbackTag != primaryTag) input.map.startingUnits.filter { it.team == fallbackTag } else emptyList()
                }
                matched
                    .sortedWith(compareBy<com.rustedwarfare.reforge.core.content.MapStartingUnit>({ it.row }, { it.col }))
                    .map { Position(it.worldX, it.worldY) }
            }
            val anchors = ArrayList<Position>()
            for (pos in candidatePositions) {
                val nearExisting = anchors.any { anchor ->
                    val dx = pos.x - anchor.x
                    val dy = pos.y - anchor.y
                    dx * dx + dy * dy <= clusterRadiusSq
                }
                if (!nearExisting) {
                    anchors += pos
                }
            }
            out[pid] = Collections.unmodifiableList(anchors)
        }
        return Collections.unmodifiableMap(out)
    }

    private fun dispatchAiGroupMove(
        handle: WorldHandle,
        pid: String,
        sink: AiCommandSink,
        unitIds: Collection<String>,
        target: Position,
        cohortEscort: Boolean,
        append: Boolean,
        attackMove: Boolean,
    ): List<ActionResult> {
        if (unitIds.isEmpty()) return emptyList()
        val distinctIds = LinkedHashSet(unitIds)
        val group = if (distinctIds.size >= 2) {
            requestGroupMove(pid, distinctIds, target, cohortEscort)
        } else null
        val results = ArrayList<ActionResult>(distinctIds.size)
        val prefix = if (attackMove) "gamove" else "gmove"
        for (uid in distinctIds) {
            val actionId = sink.nextActionId(prefix)
            val result = if (attackMove) {
                val action = AttackMoveAction(
                    actionId = actionId,
                    actorPlayerId = pid,
                    unitId = uid,
                    target = target,
                    world = handle,
                    cohortEscort = cohortEscort,
                    append = append,
                )
                if (group != null && uid in group.members) submitGroupAttackMove(action, group) else submit(action)
            } else {
                val action = MoveAction(
                    actionId = actionId,
                    actorPlayerId = pid,
                    unitId = uid,
                    target = target,
                    world = handle,
                    cohortEscort = cohortEscort,
                    append = append,
                )
                if (group != null && uid in group.members) submitGroupMove(action, group) else submit(action)
            }
            results += result
        }
        return Collections.unmodifiableList(results)
    }

    private data class ActiveAiSeatExecution(
        val playerId: String,
        val controller: AiController,
        val runController: Boolean,
        val policies: LinkedHashMap<String, UnitSkillPolicy>?,
        var baselineObservation: PlayerObservation? = null,
    )

    private fun captureBaselineForAiControllers(): Pair<Observation, Observation?> {
        val state = steps.current
        val isDeferredPlaceholder = state.committedObservation?.sampleId?.contains(":deferred:") == true
        if (isDeferredPlaceholder) {
            val hasBetweenStepPending = pendingEvents.isNotEmpty() ||
                pendingActionResults.isNotEmpty() ||
                pendingProjectileEvents.isNotEmpty() ||
                state.pendingSoundTriggers.isNotEmpty()
            val transientCommitted = makeObservation(
                observedStep = stepIndex,
                observedTime = simulationTime,
                advanced = hasAdvanced,
                observedRevision = revision,
                includeDeferredWindow = true,
                includeCurrentPending = false,
                drainDeferredWindow = false,
                registerUnmaterialized = false,
            )
            val transientCurrent = if (hasBetweenStepPending) {
                makeObservation(
                    observedStep = stepIndex,
                    observedTime = simulationTime,
                    advanced = hasAdvanced,
                    observedRevision = revision,
                    includeDeferredWindow = false,
                    includeCurrentPending = true,
                    drainDeferredWindow = false,
                    registerUnmaterialized = false,
                )
            } else {
                transientCommitted
            }
            transientCurrent.ensureMaterialized()
            return transientCurrent to transientCommitted
        }
        val obs = observe().also { it.ensureMaterialized() }
        return obs to committedObservation
    }

    private fun runRegisteredAiControllers(upcomingStepIndex: Long) {
        val input = scenario ?: return
        if (input.map.isStrategicAiDisabled) return
        if (matchRules.isMatchFinished) return
        val handle = activeWorld ?: return
        var activeSeats: ArrayList<ActiveAiSeatExecution>? = null
        for (i in 0 until input.players.size) {
            val player = input.players[i]
            if (player.control != PlayerControl.AI) continue
            val pid = player.playerId
            if (matchRules.isPlayerEliminated(pid)) continue
            val controller = aiControllers[pid] ?: NoOpAiController
            val runController = controller !== NoOpAiController && controller.shouldRun(upcomingStepIndex)
            val playerPolicies = unitSkillPoliciesByPlayer[pid]?.takeIf { it.isNotEmpty() }
            if (!runController && playerPolicies == null) continue
            val list = activeSeats ?: ArrayList<ActiveAiSeatExecution>(input.players.size).also { activeSeats = it }
            list.add(ActiveAiSeatExecution(pid, controller, runController, playerPolicies))
        }
        val seatsToRun = activeSeats ?: return
        val (sharedBaselineObs, sharedCommitted) = captureBaselineForAiControllers()
        materializeRetainedSnapshotsBeforeInPlaceMutation()
        val sharedOwners = buildActionResultOwners(sharedBaselineObs, sharedCommitted)
        val (sharedReclaimed, sharedNativePlacements) = buildUnitVisibilityMetadata()
        // Pre-project every qualifying AI seat's PlayerObservation BEFORE executing any seat's onStep/policy
        // so immediate actions submitted by an earlier seat (e.g. CancelConstructionAction, attachment offset,
        // or SurrenderAction) never leak into or tear a later seat's step-start observation.
        for (seatIdx in 0 until seatsToRun.size) {
            val seat = seatsToRun[seatIdx]
            seat.baselineObservation = observePlayerWithBaseline(
                world = handle,
                input = input,
                playerId = seat.playerId,
                observation = sharedBaselineObs,
                committed = sharedCommitted,
                owners = sharedOwners,
                reclaimedOwners = sharedReclaimed,
                nativeTransportPlacements = sharedNativePlacements,
            )
        }
        inAiBatchSubmission = true
        aiBatchDirtiedObservation = false
        try {
            for (seatIdx in 0 until seatsToRun.size) {
                if (matchRules.isMatchFinished) break
                val seat = seatsToRun[seatIdx]
                val pid = seat.playerId
                if (matchRules.isPlayerEliminated(pid)) continue
                val obs = checkNotNull(seat.baselineObservation)
                val sink = object : AiCommandSink {
                    override val world: WorldHandle get() = handle
                    override val playerId: String get() = pid

                    override fun nextActionId(prefix: String): String {
                        val sanitized = prefix.filter {
                            (it in 'A'..'Z') || (it in 'a'..'z') || (it in '0'..'9') || it == '.' || it == '_' || it == ':' || it == '-'
                        }.ifEmpty { "ai" }
                        aiActionSequence = Math.incrementExact(aiActionSequence)
                        return "$sanitized:$pid:$stepIndex:$aiActionSequence"
                    }

                    override fun submit(action: Action): ActionResult {
                        if (action.actorPlayerId != pid) {
                            return ActionResult.Rejected(
                                action.actionId,
                                SimulationError("actor-mismatch", "AiCommandSink for '$pid' cannot submit on behalf of '${action.actorPlayerId}'"),
                            )
                        }
                        return this@SimulationContext.submit(action)
                    }

                    override fun submitGroupMove(
                        unitIds: Collection<String>,
                        target: Position,
                        cohortEscort: Boolean,
                        append: Boolean,
                    ): List<ActionResult> = dispatchAiGroupMove(
                        handle = handle,
                        pid = pid,
                        sink = this,
                        unitIds = unitIds,
                        target = target,
                        cohortEscort = cohortEscort,
                        append = append,
                        attackMove = false,
                    )

                    override fun submitGroupAttackMove(
                        unitIds: Collection<String>,
                        target: Position,
                        cohortEscort: Boolean,
                        append: Boolean,
                    ): List<ActionResult> = dispatchAiGroupMove(
                        handle = handle,
                        pid = pid,
                        sink = this,
                        unitIds = unitIds,
                        target = target,
                        cohortEscort = cohortEscort,
                        append = append,
                        attackMove = true,
                    )
                }
                if (seat.runController) {
                    seat.controller.onStep(obs, sink)
                }
                val playerPolicies = seat.policies
                if (playerPolicies != null && !matchRules.isMatchFinished && !matchRules.isPlayerEliminated(pid)) {
                    for (unit in obs.units) {
                        if (!unit.alive || unit.ownerPlayerId != pid) continue
                        val policy = playerPolicies[unit.typeId] ?: continue
                        policy.decideAction(obs, unit, sink)
                    }
                }
            }
        } finally {
            inAiBatchSubmission = false
            if (aiBatchDirtiedObservation) {
                aiBatchDirtiedObservation = false
                latestObservation = null
            }
        }
    }

    fun requestGroupMove(
        actor: String,
        unitIds: Collection<String>,
        click: Position,
        cohortEscort: Boolean = false,
    ): GroupMoveRequest? = commands.requestGroupMove(actor, unitIds, click, cohortEscort)

    fun submit(action: Action): ActionResult = commands.submit(action, null)

    fun submitGroupMove(action: MoveAction, plan: GroupMoveRequest): ActionResult = commands.submit(action, plan)

    fun submitGroupAttackMove(action: AttackMoveAction, plan: GroupMoveRequest): ActionResult = commands.submit(action, plan)

    private fun movePlanningInput(
        map: MapDefinition,
        action: MoveAction,
        repair: ManeuverRepair?,
        @Suppress("UNUSED_PARAMETER") delta: Double,
    ): MovePlanningInput {
        val collectDiagnostics = pathDiagnostics != null
        val unit = units[action.unitId]
        val members = if (unit != null && unit.alive && unit.carriedBy == null && unit.attachment == null &&
            unit.ownerPlayerId == action.actorPlayerId && unit.definition.movement.type != MovementType.NONE &&
            unit.tasks.firstOrNull()?.actionId == action.actionId &&
            (repair == null || ((unit.followsManeuverRoute ||
                repair == ManeuverRepair.CONTACT ||
                repair == ManeuverRepair.CONNECTION ||
                repair == ManeuverRepair.KNOWLEDGE) && unit.moveTarget == action.target))
        ) {
            val started = if (collectDiagnostics) System.nanoTime() else 0
            val terrain = planningTerrainFor(unit, map)
            val start = Transport.queryPosition(unit, map)
            val hull = HullRoute.forUnit(unit, map, maneuver = true)
            val preparation = if (collectDiagnostics) (System.nanoTime() - started).coerceAtLeast(0) else 0
            val body = unit.forkCopy()
            if (repair == ManeuverRepair.SHORE_REJOIN) body.updateNavigation { it.withPathPoints(unit.pathPoints.take(2)) }
            listOf(
                MovePlanningMember(
                    action, body, movePlanningPose(unit), start, routeRadius(unit), terrain,
                    hull, unit.birthRemaining > 0f, preparation,
                ),
            )
        } else emptyList()
        val segmentPeers = mutableListOf<MovePlanningOccupant>()
        val occupants = if (members.isEmpty()) {
            emptyList()
        } else if (repair == ManeuverRepair.SHORE_REJOIN) {
            val observer = checkNotNull(members.single().body)
            val next = observer.pathPoints.getOrNull(1)
            val contactLayer = UnitContact.layer(observer)
            if (next == null || contactLayer == null) emptyList() else {
                val swept = spatialIndex.querySwept(
                    SpatialLayer.fromContact(contactLayer),
                    observer.position,
                    next,
                    observer.definition.movementCollision.boundingRadius,
                )
                val out = ArrayList<MovePlanningOccupant>()
                for (i in 0 until swept.size) {
                    val other = swept[i]
                    val reach = observer.definition.movementCollision.boundingRadius + other.definition.movementCollision.boundingRadius
                    if (other.unitId == observer.unitId || !UnitContact.shareLayer(observer, other) ||
                        other.position.x !in minOf(observer.position.x, next.x) - reach..maxOf(observer.position.x, next.x) + reach ||
                        other.position.y !in minOf(observer.position.y, next.y) - reach..maxOf(observer.position.y, next.y) + reach ||
                        !knowsRouteOccupant(observer, other)
                    ) continue
                    out += MovePlanningOccupant(other.forkCopy(), movePlanningPose(other), idle = other.moveTarget == null, obstructsRoute = true)
                }
                out
            }
        } else if (repair == ManeuverRepair.CONTACT) {
            val observer = checkNotNull(members.single().body)
            if (observer.landingMember?.claimed != null) {
                val layerUnits = UnitContact.layer(observer)?.let { spatialIndex.allInLayer(SpatialLayer.fromContact(it)) } ?: emptyList()
                val out = ArrayList<MovePlanningOccupant>()
                for (i in 0 until layerUnits.size) {
                    val other = layerUnits[i]
                    if (other.unitId == observer.unitId || !UnitContact.shareLayer(observer, other) || !knowsRouteOccupant(observer, other)) continue
                    val peer = other.landingMember?.group === observer.landingMember?.group
                    val parkedPeer = isParkedPeer(observer, other)
                    val copiedOther = if (!peer || parkedPeer || UnitContact.inContact(observer, other)) other.forkCopy() else null
                    if (copiedOther != null && (!peer || parkedPeer)) {
                        segmentPeers += MovePlanningOccupant(
                            copiedOther, movePlanningPose(other),
                            idle = other.moveTarget == null, obstructsRoute = true,
                        )
                    }
                    if (copiedOther != null && (parkedPeer || UnitContact.inContact(observer, other) ||
                            (!peer && other.moveTarget == null))
                    ) {
                        out += MovePlanningOccupant(
                            copiedOther, movePlanningPose(other), idle = false, obstructsRoute = true,
                            fixed = parkedPeer || !canDisplaceInContact(other) || !UnitContact.canPushMass(observer, other),
                        )
                    }
                }
                out
            } else {
                val contacts = routeContacts(observer)
                val out = ArrayList<MovePlanningOccupant>(contacts.size)
                for (i in 0 until contacts.size) {
                    val it = contacts[i]
                    out += MovePlanningOccupant(
                        it.forkCopy(), movePlanningPose(it), idle = false, obstructsRoute = true,
                        fixed = isParkedPeer(observer, it) || !canDisplaceInContact(it) || !UnitContact.canPushMass(observer, it),
                    )
                }
                out
            }
        } else {
            val observer = checkNotNull(members.single().body)
            val landing = observer.landingMember
            val targetPos = members.single().action.target
            val candidates = if (repair == null && landing != null) {
                UnitContact.layer(observer)?.let { spatialIndex.allInLayer(SpatialLayer.fromContact(it)) } ?: emptyList()
            } else {
                val contactLayer = UnitContact.layer(observer)
                if (contactLayer == null) emptyList() else {
                    val ownR = observer.definition.movementCollision.boundingRadius
                    spatialIndex.queryBounds(
                        SpatialLayer.fromContact(contactLayer),
                        targetPos.x - ownR, targetPos.x + ownR,
                        targetPos.y - ownR, targetPos.y + ownR,
                    )
                }
            }
            val out = ArrayList<MovePlanningOccupant>()
            for (i in 0 until candidates.size) {
                val other = candidates[i]
                if (other.unitId == observer.unitId || !UnitContact.shareLayer(observer, other) ||
                    !knowsRouteOccupant(observer, other)
                ) continue
                val addSegmentPeer = repair == null && landing != null &&
                    (other.landingMember?.group !== landing.group || isParkedPeer(observer, other))
                val reach = observer.definition.movementCollision.boundingRadius + other.definition.movementCollision.boundingRadius
                val blocksTarget = !(canDisplaceInContact(other) && UnitContact.canPushMass(observer, other)) &&
                    ScreenPlane.distanceSquared(targetPos, other.position) <= reach * reach
                if (!addSegmentPeer && !blocksTarget) continue
                val copiedOther = other.forkCopy()
                if (addSegmentPeer) {
                    val otherPendingMove = other.moveTarget == null &&
                        (steps.current.movePlanning.pending(other.unitId) || other.unitId in steps.current.pendingFlowStart)
                    segmentPeers += MovePlanningOccupant(
                        copiedOther, movePlanningPose(other),
                        idle = other.moveTarget == null && !otherPendingMove, obstructsRoute = true,
                    )
                }
                if (blocksTarget) {
                    out += MovePlanningOccupant(copiedOther, movePlanningPose(other), idle = true, obstructsRoute = true, fixed = true)
                }
            }
            out
        }
        return MovePlanningInput(map, members, occupants, collectDiagnostics, repair, segmentPeers)
    }

    private fun movePlanningPose(unit: MutableUnit): MovePlanningPose {
        val shape = unit.definition.movementCollision
        return MovePlanningPose(
            unit.position,
            if (shape is MovementCollisionShape.Rectangle) unit.heading else 0.0,
            UnitContact.layer(unit),
            shape,
        )
    }

    private fun publishMove(
        member: MovePlanningMember,
        repair: ManeuverRepair?,
        occupants: List<String>,
        planned: PlannedMove,
        executionStep: Long,
    ) {
        val action = member.action
        val unit = units.getValue(action.unitId)
        val task = checkNotNull(unit.tasks.firstOrNull())
        val route = planned.route
        if (repair == ManeuverRepair.SHORE_REJOIN) {
            if (route != null && unit.pathPoints.size > 1 && unit.pathPoints[1] == route.position &&
                unit.pathPoints.first() == member.body?.pathPoints?.firstOrNull()
            ) {
                unit.nav = unit.nav.popFrontWaypoint(maneuverTurnWaypoint = unit.position)
                unit.resetLocalProgress()
            }
            return
        }
        planned.counters?.let { counts ->
            pathDiagnostics?.add(
                PathSearchSample(
                    action.actionId, unit.unitId, action.atStep,
                    knowledgeStores != null && knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE,
                    if (route == null) PathSearchOutcome.UNREACHABLE else PathSearchOutcome.FOUND,
                    member.inputPreparationNanos, planned.searchNanos, counts.actualSearchCalls, counts.candidatesChecked, counts.popped, counts.expanded,
                    counts.enqueued, counts.neighborsChecked, counts.heuristicCalls, route?.path?.size ?: 0,
                    reason = repair?.reason ?: PathSearchReason.USER_MOVE, executionStep = executionStep,
                    searchTarget = route?.position ?: action.target, searchStart = member.start,
                ),
            )
        }
        if (repair != null) {
            val landing = unit.landingMember
            val lostRoute = landing?.claimed != null && (route == null || planned.nearest)
            if (landing != null && lostRoute && (
                    repair == ManeuverRepair.KNOWLEDGE ||
                        (repair == ManeuverRepair.CONTACT && unit.stalledRouteTicks >= ROUTE_FAILURE_TICKS)
                    )
            ) {
                val click = landing.group.click
                val releasedContract = task.motionContract ?: MotionContract.sharedCluster(click, traversalMode = landing.group.traversalMode)
                unit.updateNavigation {
                    it.withLandingMember(LandingMember(landing.group)).bindCommandTarget(
                        target = click,
                        contract = releasedContract,
                    )
                }
                unit.taskQueue = unit.taskQueue.replaceHead(task.copy(target = click))
                unit.adoptRoute(emptyList(), click, plannedKnowledgeRevision(unit), plannedBuildingRevision(unit))
                steps.current.landingOccupancy.update(unit)
                steps.current.movePlanning.enqueue(
                    MoveAction(
                        task.actionId, unit.ownerPlayerId, unit.unitId, click, world, task.atStep,
                        cohortEscort = landing.group.traversalMode == TraversalMode.COHORT_ESCORT,
                    ),
                    selectionSize = landing.group.members.size,
                )
                pendingEvents += Event("group-destination-released", unit.unitId)
                return
            }
            if (repair == ManeuverRepair.CONTACT) {
                unit.updateNavigation { it.withLastManeuverContactRepair(executionStep) }
            }
            if (route != null) {
                if (planned.nearest && unit.landingMember != null && repair == ManeuverRepair.CONTACT) return
                if (repair == ManeuverRepair.CONTACT && route.path == unit.pathPoints) return
                if (planned.nearest) {
                    val nextNearestTarget = unit.nearestMoveTarget ?: unit.landingMember?.group?.click ?: action.target
                    val nextNearestGroup = unit.nearestMoveIsGroup || unit.landingMember != null
                    val nextMode = unit.landingMember?.group?.traversalMode
                        ?: if (action.cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
                    val nextContract = task.motionContract?.withAnchor(route.position) ?: if (unit.landingMember != null) {
                        MotionContract.sharedCluster(route.position, traversalMode = nextMode)
                    } else {
                        MotionContract.pointMove(
                            target = route.position,
                            allowShortReverse = !task.factoryExit,
                            gatheringTarget = if (task.factoryExit) null else route.position,
                            traversalMode = nextMode,
                        )
                    }
                    unit.taskQueue = unit.taskQueue.replaceHead(task.copy(target = route.position))
                    unit.updateNavigation {
                        it.bindCommandTarget(
                            target = route.position,
                            contract = nextContract,
                            followsManeuverRoute = true,
                            nearestMoveTarget = nextNearestTarget,
                            nearestMoveIsGroup = nextNearestGroup,
                        )
                    }
                }
                unit.adoptRoute(
                    route.path,
                    commands.logicalRouteTarget(unit, route.position),
                    plannedKnowledgeRevision(unit),
                    plannedBuildingRevision(unit),
                    occupants,
                    repairReset = true,
                )
                return
            }
            if (repair == ManeuverRepair.CONTACT) return
        }
        val isActivePointMarch = task.kind == UnitTaskKind.MOVE ||
            (task.kind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)
        if (route == null) {
            val amphibiousPaused = repair == ManeuverRepair.CONNECTION && unit.amphibiousState != null && isActivePointMarch
            if (!amphibiousPaused && isActivePointMarch) {
                unit.taskQueue = unit.taskQueue.pop()
            }
            unit.cancelRoute()
            if (amphibiousPaused) {
                unit.amphibiousState = unit.amphibiousState?.copy(terrainPausedMove = true)
            }
            if (planned.nearest) {
                commands.reject(action, "immobile-unit", "No legal movement from the current pose")
                return
            }
            pendingEvents += Event("movement-cancelled", unit.unitId)
            pendingEvents += Event("path-unreachable", unit.unitId)
            return
        }
        if (isActivePointMarch && task.target != route.position) unit.taskQueue = unit.taskQueue.replaceHead(task.copy(target = route.position))
        val priorGroup = unit.landingMember?.group
        val keepSharedLandingOnNearest = planned.nearest && priorGroup != null
        val nextNearestTarget = if (planned.nearest) action.target else unit.nearestMoveTarget
        val nextNearestIsGroup = when {
            planned.nearest && !keepSharedLandingOnNearest -> unit.landingMember != null
            keepSharedLandingOnNearest -> true
            else -> unit.nearestMoveIsGroup
        }
        val nextLanding = if (planned.nearest && !keepSharedLandingOnNearest) null else unit.landingMember
        val nextManeuver = (planned.nearest || (member.hull as? RectangularDeparture)?.maneuver == true) && !member.hasBirthDelay
        val publishedMode = nextLanding?.group?.traversalMode
            ?: if (action.cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
        val publishedContract = task.motionContract?.withAnchor(route.position) ?: if (nextLanding != null &&
            UnitLocomotion.movement(unit).type != MovementType.AIR
        ) {
            MotionContract.sharedCluster(nextLanding.group.click, traversalMode = publishedMode)
        } else {
            MotionContract.pointMove(
                target = route.position,
                allowShortReverse = !task.factoryExit,
                gatheringTarget = if (task.factoryExit) null else route.position,
                traversalMode = publishedMode,
            )
        }
        unit.updateNavigation {
            it.bindCommandTarget(
                target = route.position,
                originMoveId = action.actionId,
                originAtStep = action.atStep,
                contract = publishedContract,
                followsManeuverRoute = nextManeuver,
                nearestMoveTarget = nextNearestTarget,
                nearestMoveIsGroup = nextNearestIsGroup,
                nearTargetTime = 0.0,
                landingMember = nextLanding,
            )
        }
        unit.adoptRoute(
            route.path,
            commands.logicalRouteTarget(unit, route.position),
            plannedKnowledgeRevision(unit),
            plannedBuildingRevision(unit),
        )
        pendingEvents += Event("movement-started", unit.unitId)
    }

    private fun landingSitesFor(group: GroupMoveRequest, map: MapDefinition): SharedLandingSites? {
        val pools = steps.current.landingSites
        pools[group]?.let { return it }
        val queuedGroups = steps.current.queuedTaskGroups
        val members = group.trafficOrder.mapNotNull { id ->
            units[id]?.takeIf { u ->
                u.alive && (u.landingMember?.group === group || u.tasks.any { t -> queuedGroups[t.actionId] === group })
            }
        }
        if (members.isEmpty()) return null
        return SharedLandingSites.forGroup(map, group, members).also { pools[group] = it }
    }

    private fun advanceSharedLandings(map: MapDefinition, budget: PathWorkBudget, slices: MutableList<PlanningWorkSlice>?) {
        val pools = steps.current.landingSites
        if (budget.exhausted) {
            steps.current.landingsShortOfBudget = true
            return
        }
        val world = orderedUnits().toList()
        val groups = world.filter { it.alive && it.landingMember != null }.groupBy { it.landingMember!!.group }
        pools.keys.retainAll(groups.keys)
        for ((group, members) in groups) {
            val membersDriving = members.filter { it.moveTarget != null && it.landingMember!!.claimed == null && !it.landingMember!!.parked }
            if (membersDriving.isEmpty()) continue
            val pool = pools.getOrPut(group) { SharedLandingSites.forGroup(map, group, members) }
            val survey = pool.mixedBays ?: continue
            if (!membersDriving.any { pool.near(it.position) }) continue
            if (budget.limit - budget.used < 32) steps.current.landingsShortOfBudget = true
            if (budget.exhausted) continue
            val before = budget.used
            val leader = membersDriving.first()
            val index = steps.current.landingOccupancy
            fun occupied(candidateCar: MutableUnit, site: Position, arrivalHeading: Double): Boolean {
                if (index.at(site).any { id ->
                        val other = units[id] ?: return@any false
                        val state = other.landingMember ?: return@any false
                        other !== candidateCar && other.alive && UnitContact.shareLayer(candidateCar, other) &&
                            if (other.ownerPlayerId == candidateCar.ownerPlayerId) state.claimed == site || (state.parked && other.position == site)
                            else state.parked && other.position == site && knowsRouteOccupant(candidateCar, other)
                    }) return true
                return index.overlapsAnyActiveClaim(candidateCar, site, arrivalHeading, units, ::knowsRouteOccupant)
            }
            val available = budget.limit - budget.used
            val slice = PathWorkBudget(minOf(available, maxOf(1, available / 2)))
            val bays = survey.sites(planningTerrainFor(leader, map), slice)
            val decision = when {
                bays == null -> MixedLandingBays.Decision.Pending
                bays.isEmpty() -> MixedLandingBays.Decision.Ordinary
                else -> survey.choose(
                    members, bays, ::occupied, pool::near, { planningTerrainFor(it, map) },
                    pathPolicy, slice, pool::advanceExact,
                ) { car ->
                    world.filter { other ->
                        other !== car && other.alive && UnitContact.shareLayer(car, other) &&
                            (other.landingMember?.group !== group || isParkedPeer(car, other)) &&
                            knowsRouteOccupant(car, other)
                    }
                }
            }
            check(budget.take(slice.used))
            if (decision is MixedLandingBays.Decision.Claim) {
                val car = decision.car
                val site = decision.path.last()
                val prev = if (decision.path.size >= 2) decision.path[decision.path.size - 2] else car.position
                val claimHeading = if (prev != site) ScreenPlane.desired(prev, site) else car.heading
                steps.current.movePlanning.cancel(car.unitId)
                steps.current.pendingFlowStart.remove(car.unitId)
                val headTask = car.tasks.first()
                val claimContract = headTask.motionContract ?: MotionContract.sharedCluster(site)
                car.updateNavigation {
                    it.withLandingMember(LandingMember(group, claimed = site, claimedHeading = claimHeading))
                        .bindCommandTarget(
                            target = site,
                            contract = claimContract,
                            followsManeuverRoute = true,
                        )
                }
                car.taskQueue = car.taskQueue.replaceHead(headTask.copy(target = site))
                car.adoptRoute(decision.path, site, plannedKnowledgeRevision(car), plannedBuildingRevision(car))
                index.update(car)
            }
            if (budget.used > before) {
                slices?.add(
                    PlanningWorkSlice(
                        membersDriving.map { it.unitId }, PathSearchReason.USER_MOVE,
                        budget.used - before, membersDriving.all { it.landingMember?.claimed != null }, false,
                    ),
                )
            }
        }
    }

    /** Ground follows the configured source; dynamic buildings always follow owner visibility. */
    internal fun routeRadius(unit: MutableUnit): Double {
        val map = scenario?.map
        val tw = map?.tileWidth ?: 20
        val th = map?.tileHeight ?: 20
        return when (val shape = UnitLocomotion.terrainHull(unit, tw, th)) {
            is MovementCollisionShape.Rectangle -> minOf(shape.length, shape.width) / 2.0
            is MovementCollisionShape.Circle -> maxOf(shape.radius, Transport.boundaryRadius(unit))
            null -> Transport.boundaryRadius(unit)
        }
    }

    /**
     * Read-only player-knowledge-isolated navigation terrain for `(playerId, movementType)`
     * (ADR-016 / ENG-P017-004).
     */
    fun authorizedNavigationTerrain(
        world: WorldHandle,
        playerId: String,
        movementType: MovementType = MovementType.LAND,
    ): AuthorizedNavigationTerrain {
        checkKnowledgeWorld(world)
        val input = checkNotNull(scenario)
        if (input.players.none { it.playerId == playerId }) {
            throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        }
        return resolveAuthorizedTerrain(
            ownerPlayerId = playerId,
            map = input.map,
            movementType = movementType,
            escaping = false,
            overlappedBuildingCells = emptySet(),
        )
    }

    internal fun sharedFlowTerrainFor(
        ownerPlayerId: String,
        map: MapDefinition,
        movementType: MovementType,
    ): PlanningTerrain = resolveAuthorizedTerrain(
        ownerPlayerId = ownerPlayerId,
        map = map,
        movementType = movementType,
        escaping = false,
        overlappedBuildingCells = emptySet(),
    )

    /**
     * Player-authorized ground-target precheck for `Blink`, `AttachmentBlink`, and `groundLaunch` (`ADR-015`).
     * Never leaks unseen dynamic buildings or unexplored cells, while preserving full multi-layer `.tmx`
     * static overrides (`Items` / `PathingOverride`) on cells already known to [playerId].
     */
    internal fun isGroundTargetBlockedForPlayer(
        playerId: String,
        movementType: MovementType,
        column: Int,
        row: Int,
    ): Boolean {
        val baseMap = checkNotNull(currentScenario).map
        if (column !in 0 until baseMap.widthTiles || row !in 0 until baseMap.heightTiles) return true
        val stores = knowledgeStores
        if (stores == null || knowledgeRules?.pathSource != PathInformationSource.PLAYER_KNOWLEDGE) {
            if (buildingTerrain?.isBuildingCell(column, row) == true) return true
            if (movementType == MovementType.AIR || movementType == MovementType.NONE) return false
            val authMap = buildingTerrain?.collisionMap ?: baseMap
            return authMap.blockingFor(movementType).isBlocked(column, row)
        }
        if (buildingKnowledge[playerId]?.containsCell(column, row) == true) return true
        val cell = stores.getValue(playerId).snapshot(checkNotNull(activeWorld)).cell(column, row)
        val known = cell.visible || cell.lastKnownBlocked != null || cell.lastKnownGroundGid != null
        if (!known) return false
        if (movementType == MovementType.AIR || movementType == MovementType.NONE) return false
        return baseMap.blockingFor(movementType).isBlocked(column, row)
    }

    @JvmName("planningTerrainFor")
    internal fun planningTerrainFor(
        unit: MutableUnit,
        map: MapDefinition,
        movementType: MovementType = UnitLocomotion.movement(unit).type,
    ): PlanningTerrain {
        val ownerKnowledge = buildingKnowledge[unit.ownerPlayerId]
        val ownerBuildings = ownerKnowledge?.cells
        val escaping = unit.birthRemaining == 0f && ownerKnowledge != null && ownerKnowledge.containsCell(
            MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles),
            MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles),
        )
        val overlappedBuildingCells = if (unit.birthRemaining == 0f && !escaping && ownerBuildings != null && ownerBuildings.isNotEmpty()) {
            BuildingOverlapEscape.overlappedAuthorizedBuildingCells(
                unit, map, buildingTerrain, spatialIndex, units, ownerBuildings,
            )
        } else emptySet()
        return resolveAuthorizedTerrain(unit.ownerPlayerId, map, movementType, escaping, overlappedBuildingCells)
    }

    private fun resolveAuthorizedTerrain(
        ownerPlayerId: String,
        map: MapDefinition,
        movementType: MovementType,
        escaping: Boolean,
        overlappedBuildingCells: Set<Pair<Int, Int>>,
    ): PlanningTerrain {
        if (movementType == MovementType.AIR) {
            val cached = noFogPlanning[MovementType.AIR]
            if (cached != null && cached.world === activeWorld && cached.map === map) {
                planningTerrainCacheHits++
                return cached.terrain
            }
            planningTerrainCacheMisses++
            return PlanningTerrain(
                map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight,
                BooleanArray(map.widthTiles * map.heightTiles),
            ).also {
                noFogPlanning[MovementType.AIR] = CachedPlanningTerrain(world, map, null, it, movementType = movementType)
            }
        }
        val ownerBuildings = buildingKnowledge[ownerPlayerId]?.cells
        val stores = knowledgeStores
        val usesKnowledge = stores != null &&
            checkNotNull(knowledgeRules).pathSource == PathInformationSource.PLAYER_KNOWLEDGE
        // Preserve the shared legacy ground-only adapter when no building subsystem is active.
        if (!usesKnowledge && ownerBuildings == null) {
            val cached = noFogPlanning[movementType]
            if (cached != null && cached.world === activeWorld && cached.map === map && cached.movementType == movementType) {
                planningTerrainCacheHits++
                return cached.terrain
            }
            planningTerrainCacheMisses++
            return PlanningTerrain.fromNoFog(map, movementType).also {
                noFogPlanning[movementType] = CachedPlanningTerrain(world, map, null, it, movementType = movementType)
            }
        }
        val snapshot = if (usesKnowledge) checkNotNull(stores[ownerPlayerId]).snapshot(world) else null
        val cacheKey = PlayerPlanningKey(ownerPlayerId, movementType, escaping)
        val cached = playerPlanning[cacheKey]?.takeIf { it.world === activeWorld && it.map === map }
        val sameTerrainKnowledge = if (snapshot == null && cached?.knowledge == null) {
            true
        } else if (snapshot != null && cached?.knowledge != null) {
            snapshot === cached.knowledge || snapshot.terrainRevision == cached.knowledge.terrainRevision
        } else {
            false
        }
        val sameBuildings = cached != null && (cached.buildings === ownerBuildings || cached.buildings == ownerBuildings)
        if (cached != null && sameTerrainKnowledge && sameBuildings) {
            if (cached.knowledge !== snapshot) {
                playerPlanning[cacheKey] = cached.copy(knowledge = snapshot)
            }
            planningTerrainCacheHits++
            return if (overlappedBuildingCells.isEmpty()) {
                cached.terrain
            } else {
                cached.ground.withBuildingsCached((ownerBuildings ?: emptySet()) - overlappedBuildingCells)
            }
        }
        planningTerrainCacheMisses++
        val previous = cached?.knowledge
        val ground = when {
            sameTerrainKnowledge && cached != null -> cached.ground
            snapshot != null && previous != null -> cached.ground.withUpdatedKnowledge(previous, snapshot, movementType, map.tileSets)
            snapshot != null -> PlanningTerrain.fromKnowledge(snapshot, map.tileWidth, map.tileHeight, movementType, map.tileSets)
            else -> PlanningTerrain.fromNoFog(map, movementType)
        }
        val terrain = when {
            escaping -> ground
            cached != null && ground === cached.ground && sameBuildings -> cached.terrain
            cached != null && ground === cached.ground && !cached.escapingBuildings && !sameBuildings ->
                cached.terrain.withUpdatedBuildings(ground, cached.buildings ?: emptySet(), ownerBuildings ?: emptySet())
            cached != null && sameBuildings && snapshot != null && previous != null && !cached.escapingBuildings ->
                cached.terrain.withUpdatedKnowledge(previous, snapshot, movementType, map.tileSets, ownerBuildings)
            else -> ground.withBuildings(ownerBuildings ?: emptySet())
        }
        playerPlanning[cacheKey] = CachedPlanningTerrain(world, map, snapshot, terrain, ownerBuildings, escaping, movementType, ground)
        return if (overlappedBuildingCells.isEmpty()) {
            terrain
        } else {
            ground.withBuildingsCached((ownerBuildings ?: emptySet()) - overlappedBuildingCells)
        }
    }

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
    ): TacticalRouteResolution {
        val samples = pathDiagnostics
        val collectDiagnostics = samples != null
        val prepStart = if (collectDiagnostics) System.nanoTime() else 0L
        val terrain = planningTerrainFor(unit, map)
        val queriedStart = Transport.queryPosition(unit, map, start)
        val radius = routeRadius(unit)
        val hull = HullRoute.forUnit(unit, map)
        val prepNanos = if (collectDiagnostics) (System.nanoTime() - prepStart).coerceAtLeast(0L) else 0L

        val stepBudget = activeStepPlanningBudget
        val budget = when {
            mustCompleteInStep -> PathWorkBudget(Int.MAX_VALUE)
            budgetOverride != null -> budgetOverride
            stepBudget != null -> stepBudget
            else -> PathWorkBudget(movePlanningBudgetPerStep)
        }
        val usedBefore = budget.used
        val slices = if (mustCompleteInStep) null else activeStepPlanningSlices
        val request = TacticalRouteRequest(
            unitId = unit.unitId,
            actionId = actionId,
            atStep = atStep,
            start = queriedStart,
            target = target,
            radius = radius,
            targetRange = targetRange,
            terrain = terrain,
            hull = hull,
            occupancy = occupancy,
            occupantIds = occupantIds,
            reason = reason,
            isRepair = isRepair,
            collectDiagnostics = collectDiagnostics,
            inputPreparationNanos = prepNanos,
            preservedPrefix = preservedPrefix,
            preservedSuffix = preservedSuffix,
            fallbackFullTarget = fallbackFullTarget,
            isCircleShape = unit.definition.movementCollision is MovementCollisionShape.Circle,
            unreachablePolicy = unreachablePolicy,
        )
        val resolution = steps.current.movePlanning.resolveTactical(request, pathPolicy, budget, slices)
        if (mustCompleteInStep && stepBudget != null) {
            val deltaUsed = (budget.used - usedBefore).coerceAtLeast(0)
            if (deltaUsed > 0 && stepBudget.remaining > 0) {
                stepBudget.take(minOf(deltaUsed, stepBudget.remaining))
            }
        }
        if (samples != null && resolution !is TacticalRouteResolution.Pending) {
            val usedKnowledge = knowledgeStores != null && knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE
            when (resolution) {
                is TacticalRouteResolution.Ready -> {
                    val c = resolution.counters ?: PathSearchCounters()
                    val suffixPointCount = (resolution.points.size - resolution.preservedPrefixCount).coerceAtLeast(0)
                    samples += PathSearchSample(
                        actionId, unit.unitId, atStep, usedKnowledge, PathSearchOutcome.FOUND,
                        resolution.preparationNanos, resolution.searchNanos,
                        c.actualSearchCalls, c.candidatesChecked, c.popped, c.expanded, c.enqueued,
                        c.neighborsChecked, c.heuristicCalls, suffixPointCount, reason, executionStep,
                        searchTarget = target, searchStart = start,
                        preservedPrefixPointCount = resolution.preservedPrefixCount,
                    )
                }
                is TacticalRouteResolution.Unreachable -> {
                    val c = resolution.counters ?: PathSearchCounters()
                    samples += PathSearchSample(
                        actionId, unit.unitId, atStep, usedKnowledge, PathSearchOutcome.UNREACHABLE,
                        resolution.preparationNanos, resolution.searchNanos,
                        c.actualSearchCalls, c.candidatesChecked, c.popped, c.expanded, c.enqueued,
                        c.neighborsChecked, c.heuristicCalls, 0, reason, executionStep,
                        searchTarget = target, searchStart = start,
                        preservedPrefixPointCount = 0,
                    )
                }
                TacticalRouteResolution.Pending -> Unit
            }
        }
        return resolution
    }

    internal fun plannedKnowledgeRevision(unit: MutableUnit): Long =
        if (knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE)
            checkNotNull(knowledgeStores?.get(unit.ownerPlayerId)).snapshot(checkNotNull(activeWorld)).revision else -1L

    internal fun plannedBuildingRevision(unit: MutableUnit): Long = buildingKnowledge[unit.ownerPlayerId]?.revision ?: -1L

    private fun drainCompletedRepairTacticalRoutes(map: MapDefinition, executionStep: Long) {
        val completed = steps.current.movePlanning.completedRepairTacticalRequests()
        if (completed.isEmpty()) return
        for (req in completed) {
            val unit = units[req.unitId]
            if (unit == null || !unit.alive || unit.carriedBy != null) {
                steps.current.movePlanning.cancel(req.unitId)
                continue
            }
            val currentTarget = unit.moveTarget
            if (currentTarget == null ||
                (unit.originMoveId != null && req.actionId != "repair:${unit.unitId}" && unit.originMoveId != req.actionId)
            ) {
                steps.current.movePlanning.cancel(req.unitId)
                continue
            }
            val primaryRes = resolveBudgetedTacticalRoute(
                unit = unit,
                map = map,
                actionId = req.actionId,
                atStep = req.atStep,
                target = req.target,
                reason = req.reason,
                executionStep = executionStep,
                start = if (req.preservedPrefix.isNotEmpty()) req.start else unit.position,
                targetRange = req.targetRange,
                occupancy = req.occupancy,
                occupantIds = req.occupantIds,
                isRepair = true,
                preservedPrefix = req.preservedPrefix,
                preservedSuffix = req.preservedSuffix,
                fallbackFullTarget = req.fallbackFullTarget,
                unreachablePolicy = req.unreachablePolicy,
            )
            val res = if (primaryRes is TacticalRouteResolution.Unreachable && req.fallbackFullTarget != null) {
                val fallbackRange = (unit.motionContract?.goal as? MotionGoalGeometry.RangeBand)?.range ?: 0.0
                resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = req.actionId,
                    atStep = req.atStep,
                    target = req.fallbackFullTarget,
                    reason = req.reason,
                    executionStep = executionStep,
                    targetRange = fallbackRange,
                    isRepair = true,
                    unreachablePolicy = req.unreachablePolicy,
                )
            } else primaryRes
            when (res) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    if (FactoryExit.isNativeSeaDeparture(unit)) continue
                    when (req.unreachablePolicy) {
                        TacticalUnreachablePolicy.SILENT_IGNORE -> continue
                        TacticalUnreachablePolicy.STALL_MOVE_GUARDED -> {
                            if (unit.stalledRouteTicks < ROUTE_FAILURE_TICKS) continue
                            val head = unit.tasks.firstOrNull()
                            val hk = head?.kind
                            if (hk == UnitTaskKind.MOVE || (hk == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)) {
                                steps.current.queuedTaskGroups.remove(head.actionId)
                                unit.taskQueue = unit.taskQueue.pop()
                            }
                            unit.cancelRoute()
                            pendingEvents += Event("movement-cancelled", unit.unitId)
                            pendingEvents += Event("path-unreachable", unit.unitId)
                        }
                        TacticalUnreachablePolicy.CANCEL_ROUTE -> {
                            val head = unit.tasks.firstOrNull()
                            val hk = head?.kind
                            val isActivePointMarch = hk?.isPointMarch == true && unit.tacticalCombatTargetId == null
                            val pauseAmphibious = isActivePointMarch && unit.amphibiousState != null
                            if (hk == UnitTaskKind.BUILD) {
                                unit.pauseRoute()
                            } else {
                                unit.cancelRoute()
                                if (isActivePointMarch && !pauseAmphibious && !head.factoryExit &&
                                    (unit.tasks.size > 1 || hk == UnitTaskKind.ATTACK_MOVE)
                                ) {
                                    steps.current.queuedTaskGroups.remove(head.actionId)
                                    unit.taskQueue = unit.taskQueue.pop()
                                }
                            }
                            unit.amphibiousState = unit.amphibiousState?.copy(
                                terrainPausedMove = pauseAmphibious,
                            )
                            pendingEvents += Event("movement-cancelled", unit.unitId)
                            pendingEvents += Event("path-unreachable", unit.unitId)
                        }
                    }
                }
                is TacticalRouteResolution.Ready -> {
                    unit.adoptRoute(
                        res.points,
                        commands.logicalRouteTarget(unit, currentTarget),
                        plannedKnowledgeRevision(unit),
                        plannedBuildingRevision(unit),
                        req.occupantIds,
                    )
                }
            }
        }
    }

    private fun replanForKnowledge(map: MapDefinition, executionStep: Long) {
        if (pendingKnowledgeDiscoveries.isEmpty() && pendingBuildingDiscoveries.isEmpty()) return
        val mapWidth = map.widthTiles.toDouble() * map.tileWidth
        val mapHeight = map.heightTiles.toDouble() * map.tileHeight
        for (unit in orderedUnits()) {
            if (unit.carriedBy != null) continue
            if (UnitLocomotion.movement(unit).type == MovementType.AIR) continue
            if (unit.birthRemaining > 0f) continue
            val target = unit.moveTarget ?: continue
            val lmFlow = unit.landingMember
            if (trafficSeparationEnabled && lmFlow != null && lmFlow.claimed == null &&
                lmFlow.group.flowFieldEligible &&
                steps.current.flowFields.activeFieldCount() > 0 &&
                steps.current.flowFields.hasValidGuidanceFor(unit, planningTerrainFor(unit, map))
            ) continue
            val snapshot = knowledgeStores?.get(unit.ownerPlayerId)?.snapshot(world)
            val ground = pendingKnowledgeDiscoveries[unit.ownerPlayerId].orEmpty()
            val buildings = pendingBuildingDiscoveries[unit.ownerPlayerId].orEmpty()
            val clearanceRadius = UnitLocomotion.terrainPassabilityRadius(unit, map.tileWidth, map.tileHeight)
            val affectedGround = ground.any { (cell, discoveredAt) ->
                knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE &&
                    discoveredAt > unit.lastPlannedKnowledgeRevision && checkNotNull(snapshot)
                        .movementBlocked(cell.first, cell.second, UnitLocomotion.movement(unit).type, map.tileSets) &&
                    KnowledgePathImpact.affectsSegment(
                        unit.position, unit.pathPoints, target, clearanceRadius,
                        cell.first, cell.second, map.tileWidth, map.tileHeight, mapWidth, mapHeight,
                    )
            }
            val affected = affectedGround || buildings.any { (cell, discoveredAt) ->
                discoveredAt > unit.lastPlannedBuildingRevision && cell in checkNotNull(buildingKnowledge[unit.ownerPlayerId]).cells &&
                    KnowledgePathImpact.affectsSegment(
                        unit.position, unit.pathPoints, target, clearanceRadius,
                        cell.first, cell.second, map.tileWidth, map.tileHeight, mapWidth, mapHeight,
                    )
            }
            if (!affected) continue
            if (unit.followsManeuverRoute || unit.landingMember != null) {
                scheduleManeuverRepair(unit, target, ManeuverRepair.KNOWLEDGE)
                continue
            }
            if (unit.attackCommand != null) unit.lastAttackPathAttemptStep = executionStep
            val terrain = planningTerrainFor(unit, map)
            val oldPath = unit.pathPoints.toList()
            val prefix = mutableListOf<Position>()
            var from = unit.position
            val boundaryR = routeRadius(unit)
            for (point in oldPath) {
                if (!PlanningSegmentClearance.allows(terrain, Transport.queryPosition(unit, map, from), point, boundaryR, clearanceRadius)) break
                prefix += point
                from = point
            }
            val smallMapSync = map.widthTiles * map.heightTiles <= 16_384
            val rangeForSearch = (unit.motionContract?.goal as? MotionGoalGeometry.RangeBand)?.range ?: 0.0
            val primaryRes = if (prefix.isNotEmpty() && prefix.size < oldPath.size) {
                resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = checkNotNull(unit.originMoveId),
                    atStep = unit.originAtStep,
                    target = target,
                    reason = PathSearchReason.KNOWLEDGE_REPLAN,
                    executionStep = executionStep,
                    start = prefix.last(),
                    targetRange = rangeForSearch,
                    isRepair = true,
                    preservedPrefix = prefix,
                    mustCompleteInStep = smallMapSync,
                )
            } else null
            val finalRes = when (primaryRes) {
                is TacticalRouteResolution.Ready, TacticalRouteResolution.Pending -> primaryRes
                is TacticalRouteResolution.Unreachable, null -> resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = checkNotNull(unit.originMoveId),
                    atStep = unit.originAtStep,
                    target = target,
                    reason = PathSearchReason.KNOWLEDGE_REPLAN,
                    executionStep = executionStep,
                    start = unit.position,
                    targetRange = rangeForSearch,
                    isRepair = true,
                    mustCompleteInStep = smallMapSync,
                )
            }
            when (finalRes) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    if (FactoryExit.isNativeSeaDeparture(unit)) continue
                    if (unit.tasks.firstOrNull()?.kind == UnitTaskKind.BUILD) unit.pauseRoute()
                    else unit.cancelRoute()
                    pendingEvents += Event("movement-cancelled", unit.unitId)
                    pendingEvents += Event("path-unreachable", unit.unitId)
                }
                is TacticalRouteResolution.Ready -> {
                    unit.adoptRoute(
                        finalRes.points,
                        commands.logicalRouteTarget(unit, checkNotNull(unit.moveTarget)),
                        plannedKnowledgeRevision(unit),
                        plannedBuildingRevision(unit),
                    )
                }
            }
        }
    }

    private fun repairInvalidConnections(map: MapDefinition, executionStep: Long) {
        for (unit in orderedUnits()) {
            if (unit.carriedBy != null) continue
            if (unit.amphibiousState?.terrainPausedMove == true && UnitLocomotion.movement(unit).type == MovementType.AIR) {
                val task = unit.tasks.firstOrNull()?.takeIf { it.kind.isPointMarch && unit.tacticalCombatTargetId == null }
                if (unit.alive && unit.moveTarget == null && task?.target != null) {
                    val resumeMode = if (task.cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
                    val resumeContract = task.motionContract ?: MotionContract.pointMove(
                        target = task.target,
                        allowShortReverse = !task.factoryExit,
                        gatheringTarget = if (task.factoryExit) null else task.target,
                        traversalMode = resumeMode,
                    )
                    unit.updateNavigation {
                        it.bindCommandTarget(
                            target = task.target,
                            originMoveId = task.actionId,
                            originAtStep = task.atStep,
                            contract = resumeContract,
                        )
                    }
                    commands.resumeProductionRoute(unit, map, executionStep)
                }
                unit.amphibiousState = checkNotNull(unit.amphibiousState).copy(terrainPausedMove = false)
            }
            if (UnitLocomotion.movement(unit).type == MovementType.AIR) continue
            if (unit.birthRemaining > 0f) continue
            if (FactoryExit.isNativeSeaDeparture(unit)) continue
            if (steps.current.movePlanning.pending(unit.unitId)) continue
            val target = unit.moveTarget ?: continue
            val lmFlow = unit.landingMember
            if (trafficSeparationEnabled && lmFlow != null && lmFlow.claimed == null &&
                lmFlow.group.flowFieldEligible &&
                steps.current.flowFields.activeFieldCount() > 0 &&
                steps.current.flowFields.hasValidGuidanceFor(unit, planningTerrainFor(unit, map))
            ) continue
            val first = unit.pathPoints.firstOrNull() ?: continue
            val terrain = planningTerrainFor(unit, map)
            val start = Transport.queryPosition(unit, map)
            val radius = routeRadius(unit)
            val firstConnectionClear = PlanningSegmentClearance.allows(terrain, start, first, radius)
            if (unit.followsManeuverRoute) {
                if (!firstConnectionClear) scheduleManeuverRepair(unit, target, ManeuverRepair.CONNECTION)
                continue
            }
            val nearCornerStall = unit.pathPoints.size > 1 &&
                ScreenPlane.distanceSquared(unit.position, first) < 9.0 &&
                !PlanningSegmentClearance.allows(terrain, start, unit.pathPoints[1], radius)
            if (firstConnectionClear && !nearCornerStall) continue
            val headTaskKind = unit.tasks.firstOrNull()?.kind
            if ((headTaskKind == UnitTaskKind.MOVE || (headTaskKind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)) &&
                unit.originMoveId != null
            ) {
                scheduleManeuverRepair(unit, target, ManeuverRepair.CONNECTION)
                continue
            }
            if (unit.attackCommand != null) unit.lastAttackPathAttemptStep = executionStep
            val rangeForSearch = (unit.motionContract?.goal as? MotionGoalGeometry.RangeBand)?.range ?: 0.0
            val oldPath = unit.pathPoints.toList()
            val tailIsClear = !nearCornerStall && rangeForSearch == 0.0 && oldPath.size > 1 && oldPath.zipWithNext().all { (a, b) ->
                PlanningSegmentClearance.allows(terrain, a, b, radius)
            }
            val repairActionId = if (pathDiagnostics != null) checkNotNull(unit.originMoveId) else (unit.originMoveId ?: "repair:${unit.unitId}")
            val smallMapSync = map.widthTiles * map.heightTiles <= 16_384
            val connectorRes = if (tailIsClear) {
                resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = repairActionId,
                    atStep = unit.originAtStep,
                    target = first,
                    reason = PathSearchReason.ROUTE_REPAIR,
                    executionStep = executionStep,
                    isRepair = true,
                    preservedSuffix = oldPath.drop(1),
                    fallbackFullTarget = target,
                    mustCompleteInStep = smallMapSync,
                )
            } else null
            val finalRes = when (connectorRes) {
                is TacticalRouteResolution.Ready -> connectorRes
                TacticalRouteResolution.Pending -> TacticalRouteResolution.Pending
                is TacticalRouteResolution.Unreachable, null -> resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = repairActionId,
                    atStep = unit.originAtStep,
                    target = target,
                    reason = PathSearchReason.ROUTE_REPAIR,
                    executionStep = executionStep,
                    targetRange = rangeForSearch,
                    isRepair = true,
                    mustCompleteInStep = smallMapSync,
                )
            }
            when (finalRes) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    val head = unit.tasks.firstOrNull()
                    val hk = head?.kind
                    val isActivePointMarch = hk?.isPointMarch == true && unit.tacticalCombatTargetId == null
                    val pauseAmphibious = isActivePointMarch && unit.amphibiousState != null
                    if (hk == UnitTaskKind.BUILD) {
                        unit.pauseRoute()
                    } else {
                        unit.cancelRoute()
                        if (isActivePointMarch && !pauseAmphibious && !head.factoryExit &&
                            (unit.tasks.size > 1 || hk == UnitTaskKind.ATTACK_MOVE)
                        ) {
                            steps.current.queuedTaskGroups.remove(head.actionId)
                            unit.taskQueue = unit.taskQueue.pop()
                        }
                    }
                    unit.amphibiousState = unit.amphibiousState?.copy(
                        terrainPausedMove = pauseAmphibious,
                    )
                    pendingEvents += Event("movement-cancelled", unit.unitId)
                    pendingEvents += Event("path-unreachable", unit.unitId)
                }
                is TacticalRouteResolution.Ready -> {
                    unit.adoptRoute(
                        finalRes.points,
                        commands.logicalRouteTarget(unit, checkNotNull(unit.moveTarget)),
                        plannedKnowledgeRevision(unit),
                        plannedBuildingRevision(unit),
                    )
                }
            }
        }
    }

    internal fun isCurrentSandboxWorld(handle: WorldHandle): Boolean = !closed && activeWorld === handle

    internal fun validateSandboxSpawn(command: SandboxCommand.Spawn, generation: Long, sequence: Long): SimulationError? =
        commands.validateSandboxSpawn(command, generation, sequence)

    internal fun advanceSandbox(
        step: Step,
        sandboxCommands: List<Pair<SandboxCommandRequest, SandboxCommand>>,
        materializeObservation: Boolean = true,
    ): Pair<Observation, List<SandboxCommandReceipt>> =
        commands.advanceSandbox(step, sandboxCommands, materializeObservation)

    internal fun sandboxProjectileEvidence(ids: Set<Long>): List<SandboxProjectileEvidence> =
        commands.sandboxProjectileEvidence(ids)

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
        runRegisteredAiControllers(step.stepIndex)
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
            { index, time, nextRevision -> makeObservation(index, time, true, nextRevision) },
            materializeObservation = materializeObservation,
            worldId = "${currentScenario.scenarioId}:$worldGeneration",
            profiler = prof,
        ) { candidate ->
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
            activeStepPlanningBudget = stepTacticalBudget
            activeStepPlanningSlices = planningSlices
            refreshStepBoardingIndex()
            try {
                val serveLandingsFirst = candidate.state.landingsShortOfBudget &&
                    !candidate.state.movePlanning.hasPendingFastLaneOrders()
                candidate.state.landingsShortOfBudget = false
                if (serveLandingsFirst) {
                    val landingBudget = PathWorkBudget(planningBudget.limit / 4)
                    advanceSharedLandings(currentScenario.map, landingBudget, planningSlices)
                    check(planningBudget.take(landingBudget.used))
                }
                val p2UsedFirstPass = candidate.state.movePlanning.advance(
                    pathPolicy,
                    planningBudget,
                    { request, repair -> movePlanningInput(currentScenario.map, request, repair, step.delta) },
                    { member, repair, occupants, plan ->
                        publishMove(member, repair, occupants, plan, step.stepIndex)
                        units[member.action.unitId]?.let(candidate.state.landingOccupancy::update)
                    },
                    planningSlices,
                    liveUnitCount = { units.size },
                    executionStep = step.stepIndex,
                )
                if (!serveLandingsFirst) advanceSharedLandings(currentScenario.map, planningBudget, planningSlices)
                if (planningBudget.used > 0) stepTacticalBudget.take(planningBudget.used)
                drainCompletedRepairTacticalRoutes(currentScenario.map, step.stepIndex)
                for (unit in orderedUnits()) {
                    if (unit.alive && unit.carriedBy == null && unit.tasks.firstOrNull()?.kind == UnitTaskKind.PATROL) {
                        combat.retainedPatrolTarget(unit)
                    }
                }
                replanForKnowledge(currentScenario.map, step.stepIndex)
                repairInvalidConnections(currentScenario.map, step.stepIndex)
                val extraSync = (stepTacticalBudget.used - planningBudget.used).coerceAtLeast(0)
                if (extraSync > 0) planningBudget.take(minOf(extraSync, planningBudget.remaining))
                if (!planningBudget.exhausted && candidate.state.movePlanning.hasPendingRepairs()) {
                    val beforeSecondPass = planningBudget.used
                    candidate.state.movePlanning.advance(
                        pathPolicy,
                        planningBudget,
                        { request, repair -> movePlanningInput(currentScenario.map, request, repair, step.delta) },
                        { member, repair, occupants, plan ->
                            publishMove(member, repair, occupants, plan, step.stepIndex)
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
                    drainCompletedRepairTacticalRoutes(currentScenario.map, step.stepIndex)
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
                    ::knowsRouteOccupant,
                    survey,
                    gateBudget,
                    entranceTracker = candidate.state.passageTracker,
                )
                candidate.state.gateWorkDeferred = survey.shortOfBudget
                val repairBudget = PathWorkBudget((backgroundSlack - gateBudget.used).coerceAtLeast(0))
                val seaDepartureWaiting = FactoryExit.waitingNativeSeaDepartures(currentScenario.map, units)
                val repairSlicesStart = planningSlices?.size ?: 0
                recoverStalledMoves(currentScenario.map, step.stepIndex, passageWaiting, seaDepartureWaiting, repairBudget)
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
                prepareRouteSuccessors(currentScenario.map, step.stepIndex, candidate.routeContinuationSamples)
                if (prof != null) {
                    val now = System.nanoTime()
                    prof.addNanos(SimHotspotStage.NAV_PLAN, now - phaseMark)
                    phaseMark = now
                }
                val ownerBounds = HashMap<String, DoubleArray>(4)
                for (u in units.values) {
                    if (!u.alive || u.carriedBy != null || u.health == null) continue
                    val own = u.ownerPlayerId
                    val box = ownerBounds.getOrPut(own) {
                        doubleArrayOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
                    }
                    val ux = u.position.x
                    val uy = u.position.y
                    if (ux < box[0]) box[0] = ux
                    if (ux > box[1]) box[1] = ux
                    if (uy < box[2]) box[2] = uy
                    if (uy > box[3]) box[3] = uy
                }
                combat.beginStepOwnerBounds(ownerBounds, units.size)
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
                    var fastStartedAny = false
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
                            fastStartedAny = true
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
                    if (fastStartedAny) {
                        if (prof != null) {
                            val now = System.nanoTime()
                            prof.addNanos(SimHotspotStage.NAV_FLOW, now - phaseMark)
                            phaseMark = now
                        }
                        spatialIndex.beginStep(canDisplace = ::canDisplaceInContact)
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
                val hasMultipleAliveOwners = hasHostileOwnerPair(ownerBounds.keys, currentScenario.players)
                for (unit in orderedUnits().toList()) {
                    advanceSingleUnitInStep(
                        unit = unit,
                        currentScenario = currentScenario,
                        step = step,
                        candidate = candidate,
                        passageWaiting = passageWaiting,
                        seaDepartureWaiting = seaDepartureWaiting,
                        hasMultipleAliveOwners = hasMultipleAliveOwners,
                        loopTimers = loopTimers,
                    )
                }
                val unitPlanNanos = loopTimers?.get(0) ?: 0L
                val unitAvoidNanos = loopTimers?.get(1) ?: 0L
                combat.updateProjectiles(step.delta, candidate.stepStartNextObjectId)
                for (parent in orderedUnits()) {
                    val pending = parent.spiderBlink ?: continue
                    if (parent.alive && !parent.reclaimed && parent.carriedBy == null && pending.queuedAt < step.stepIndex) {
                        val authMap = steps.current.buildingTerrain?.collisionMap ?: currentScenario.map
                        AttachmentBlink.advanceParent(steps.current, parent, pending, authMap)
                    }
                }
                UnitAttachments.settleLifecycle(steps.current, currentScenario)
                missileTargets = missileTargets?.refresh(orderedUnits())
                matchRules.evaluateStepRules(step.stepIndex, candidate.state.simulationTime + step.delta)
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
                candidate.stageKnowledge(matchRules.prepareAutomaticKnowledge())
                val stagedBld = matchRules.prepareBuildings(candidate.vision)
                stagedBuildingsForCache = stagedBld
                candidate.stageBuildings(stagedBld)
                if (prof != null) {
                    prof.addNanos(SimHotspotStage.SIM_VISION, System.nanoTime() - phaseMark)
                }
                if (injectFailureAfterUpdate) throw IllegalStateException("Injected candidate step failure")
            } finally {
                clearStepBoardingIndex()
                combat.endStepOwnerBounds()
                activeStepPlanningBudget = null
                activeStepPlanningSlices = null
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
            AmphibiousJetMotion.advanceCorpse(unit, currentScenario.map, step.delta)
            WaterBody.advanceCorpse(unit, currentScenario.map, step.delta)
            HoverMotion.advanceCorpse(unit, currentScenario.map, step.delta)
            Transport.advanceCorpse(unit, currentScenario.map, step.delta)
            val corpseCargo = unit.transportState?.passengerIds
            NautilusMotion.advanceCorpse(unit, units, currentScenario.map, step.delta)
            if (corpseCargo != null && unit.transportState?.passengerIds.isNullOrEmpty()) {
                combat.notifyUnitDisplacedOutsideBounds()
                for (cid in corpseCargo) units[cid]?.let(spatialIndex::relocate)
            }
            AaBeamGunship.advanceCorpse(unit, currentScenario.map, step.delta)
            return
        }
        if (unit.carriedBy != null) return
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
        if (unit.carriedBy != null) return
        unit.snapshotDispatchWindow()
        if ((unit.definition.builder != null || unit.definition.maintenance != null) && BuildingWork.isReady(unit)) {
            val planT0 = if (loopTimers != null && constructionActivity) System.nanoTime() else 0L
            matchRules.updateConstruction(unit, currentScenario, step)
            if (planT0 != 0L && loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
        }
        buildingWork.advanceAutomatic(unit, currentScenario, step.delta) {
            checkNotNull(missileTargets).repairCandidates(
                unit.position.x.toFloat(),
                unit.position.y.toFloat(),
                BuildingWork.automaticRange(unit),
                units,
            )
        }
        val factoryWork = unit.definition.production != null
        val factoryActionAtHead = factoryWork && matchRules.unitActionHead(unit) != null
        if (factoryWork && !factoryActionAtHead && BuildingWork.isReady(unit)) {
            if (checkNotNull(productionLedger).upgradeAtHead(unit.unitId)) matchRules.advanceUpgrade(unit)
            else matchRules.advanceProduction(unit, currentScenario)
        }
        val economicBuilding = unit.definition.income != null && unit.definition.construction != null
        if (economicBuilding && BuildingWork.isReady(unit)) matchRules.advanceUpgrade(unit)
        if (BuildingWork.isReady(unit)) matchRules.advanceIncome(unit, step.delta.toFloat())
        if (!constructionActivity) {
            commands.advanceTacticalTasks(unit, currentScenario, step, candidate, previousRequest, loopTimers)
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
            updateUnit(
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
            if (unit.definition.energy?.dieOnZero != true) WeaponEnergy.advance(unit, step.delta)
            val queueBeforeAction = if (actionForm.customActions != null) matchRules.unitActionQueue(unit) else emptyList()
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
                if (actionLayerBefore == ContactLayer.SUBMERGED && UnitContact.layer(unit) == ContactLayer.SURFACE) {
                    val posBeforeDepen = unit.position
                    if (!BuoyantDepenetration.depenetrateOnSurface(unit, units, spatialIndex, currentScenario.map, buildingTerrain)) {
                        unit.height = actionHeightBefore
                        spatialIndex.relocate(unit)
                        val blocked = Event("movement-blocked", unit.unitId)
                        if (blocked !in pendingEvents) pendingEvents += blocked
                    } else if (unit.position != posBeforeDepen) {
                        combat.notifyUnitDisplacedOutsideBounds()
                    }
                }
                productionLedger = CustomUnitActions.reconcilePostConversion(
                    unit, actionForm, currentScenario.unitDefinitions, queueBeforeAction, actionCompleted, productionLedger)
            }
            CustomUnitActions.constrain(unit, step.delta, matchRules.unitActionHead(unit))
        }
        val avoidPoseT0 = if (trackAvoid) System.nanoTime() else 0L
        if (unit.definition.blink != null && unit.blinkCooldownUntil > blinkCooldown) {
            combat.notifyUnitDisplacedOutsideBounds()
            commands.resumeProductionRoute(unit, currentScenario.map, step.stepIndex)
        } else if (!fourLegged && !holdShowcasePose) {
            updateUnit(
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
        val acceptsHeight = { height: Double ->
            val allowed = UnitContact.canChangeHeight(unit, height, spatialIndex, currentScenario.map, buildingTerrain)
            if (!allowed) {
                val blocked = Event("movement-blocked", unit.unitId)
                if (blocked !in pendingEvents) pendingEvents += blocked
            }
            allowed
        }
        val acceptsSurfacingOrHeight = { height: Double ->
            val allowed = BuoyantDepenetration.canSurfaceAndDepenetrate(
                unit, height, units, spatialIndex, currentScenario.map, buildingTerrain,
            )
            if (!allowed) {
                val blocked = Event("movement-blocked", unit.unitId)
                if (blocked !in pendingEvents) pendingEvents += blocked
            }
            allowed
        }
        val freezeVerticalPose = unit.exhibitionPedestal || unit.immortalTarget
        val passengersBeforeUnload = unit.transportState?.passengerIds
        if (!unit.exhibitionPedestal && (!unit.immortalTarget || unit.definition.movement.type == MovementType.AIR)) {
            FlightMotion.advancePose(unit, currentScenario.map, step.delta, acceptsHeight)
        }
        if (!freezeVerticalPose) {
            NautilusMotion.advance(unit, step.delta, acceptsSurfacingOrHeight)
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
            pendingEvents += Transport.advance(unit, units, currentScenario.map, step.delta, acceptsHeight)
        }
        if (passengersBeforeUnload != null) {
            val remaining = unit.transportState?.passengerIds.orEmpty()
            if (remaining.size < passengersBeforeUnload.size) {
                combat.notifyUnitDisplacedOutsideBounds()
                for (pid in passengersBeforeUnload) {
                    if (pid !in remaining) {
                        val unloaded = units[pid]
                        if (unloaded != null) {
                            spatialIndex.relocate(unloaded)
                            for (cid in unloaded.attachmentIds.values) units[cid]?.let(spatialIndex::relocate)
                        }
                    }
                }
            }
        }
        if (!unit.exhibitionPedestal && (unit.transportState == null || unit.definition.transport == TransportProfile.AUTHORED))
            HoverMotion.advancePose(unit, step.delta)
        if (!freezeVerticalPose && SubmarineMotion.advance(unit, step.delta, acceptsSurfacingOrHeight, currentScenario.map))
            pendingEvents += Event("submarine-threshold-crossed", unit.unitId)
        if (!freezeVerticalPose && AmphibiousJetMotion.advance(unit, currentScenario.map, step.delta, acceptsHeight))
            pendingEvents += Event("amphibious-threshold-crossed", unit.unitId)
        spatialIndex.relocate(unit)
        if (!unit.exhibitionPedestal) {
            MechGait.advance(unit, step.delta)
            MechMotion.requireFinitePose(unit)
        }
        unit.finishMovementRequest()
        if (avoidPoseT0 != 0L && loopTimers != null) loopTimers[1] += (System.nanoTime() - avoidPoseT0).coerceAtLeast(0L)
        if (BuildingWork.isReady(unit) && !unit.exhibitionPedestal) {
            combat.advanceWeaponCooldown(unit, step.delta)
            if (!economicBuilding && !factoryWork && !unit.immortalTarget) matchRules.advanceUpgrade(unit)
            val beforeAutomatic = unit.definition
            val autoQueueBefore = if (beforeAutomatic.customActions != null) matchRules.unitActionQueue(unit) else emptyList()
            if (!unit.exhibitionKeepAlive && !unit.immortalTarget && matchRules.withUnitActionQueue(unit) {
                    CustomUnitActions.advanceAutomatic(unit, currentScenario.unitDefinitions, currentScenario.map, step.delta)
                }
            ) {
                if (beforeAutomatic !== unit.definition) {
                    spatialIndex.relocate(unit)
                    productionLedger = CustomUnitActions.reconcilePostConversion(
                        unit, beforeAutomatic, currentScenario.unitDefinitions, autoQueueBefore, false, productionLedger)
                }
                pendingEvents += Event("unit-action-automatic", unit.unitId)
            }
            combat.regenerateHealth(unit, step.delta.toFloat())
        }
    }

    fun observe(): Observation {
        check(!closed) { "Simulation is closed" }
        return latestObservation ?: recordObservation()
    }

    fun observePlayer(world: WorldHandle, playerId: String): PlayerObservation {
        checkKnowledgeWorld(world)
        val input = checkNotNull(scenario)
        var declared = false
        for (i in 0 until input.players.size) {
            if (input.players[i].playerId == playerId) {
                declared = true
                break
            }
        }
        if (!declared) {
            throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        }
        val observation = observe()
        return observePlayerWithBaseline(
            world = world,
            input = input,
            playerId = playerId,
            observation = observation,
            committed = committedObservation,
            owners = null,
            reclaimedOwners = null,
            nativeTransportPlacements = null,
        )
    }

    private fun buildActionResultOwners(
        observation: Observation,
        committed: Observation?,
    ): IdentityHashMap<ActionResult, String> {
        val owners = IdentityHashMap<ActionResult, String>()
        committed?.actionResults?.let { committedResults ->
            for (i in 0 until committedResults.size) {
                val result = committedResults[i]
                actionResultOwners[result]?.let { owners[result] = it }
            }
        }
        val obsResults = observation.actionResults
        for (i in 0 until obsResults.size) {
            val result = obsResults[i]
            actionResultOwners[result]?.let { owners[result] = it }
        }
        return owners
    }

    private fun buildUnitVisibilityMetadata(): Pair<Map<String, String>, Set<String>> {
        var reclaimedOwners: LinkedHashMap<String, String>? = null
        var nativeTransportPlacements: HashSet<String>? = null
        for (unit in units.values) {
            if (unit.reclaimed) {
                val map = reclaimedOwners ?: LinkedHashMap<String, String>().also { reclaimedOwners = it }
                map[unit.unitId] = unit.ownerPlayerId
            }
            if (unit.nativeTransportPlacement) {
                val set = nativeTransportPlacements ?: HashSet<String>().also { nativeTransportPlacements = it }
                set.add(unit.unitId)
            }
        }
        return (reclaimedOwners ?: emptyMap()) to (nativeTransportPlacements ?: emptySet())
    }

    private fun observePlayerWithBaseline(
        world: WorldHandle,
        input: Scenario,
        playerId: String,
        observation: Observation,
        committed: Observation?,
        owners: IdentityHashMap<ActionResult, String>?,
        reclaimedOwners: Map<String, String>?,
        nativeTransportPlacements: Set<String>?,
    ): PlayerObservation {
        val vision = automaticVisionSnapshots?.getValue(playerId)
        val knowledge = knowledgeStores?.getValue(playerId)?.snapshot(world)
        val bldKnow = buildingKnowledge[playerId]
        val buildingRevision = bldKnow?.revision ?: -1L
        val actionRevision = playerActionRevisions[playerId] ?: 0L
        val existingProjector = playerObservationProjectors[playerId]
        if (existingProjector != null) {
            existingProjector.cachedIfUnchanged(
                observation = observation,
                committed = committed,
                hasVision = vision != null,
                visionEpoch = vision?.epoch ?: 0L,
                hasKnowledge = knowledge != null,
                knowledgeRevision = knowledge?.revision ?: 0L,
                buildingRevision = buildingRevision,
                actionRevision = actionRevision,
            )?.let { return it }
        }
        val projector = existingProjector ?: PlayerObservationProjector(world, input, playerId).also {
            playerObservationProjectors[playerId] = it
        }
        val resolvedOwners = owners ?: buildActionResultOwners(observation, committed)
        val resolvedMeta = if (reclaimedOwners != null && nativeTransportPlacements != null) {
            reclaimedOwners to nativeTransportPlacements
        } else {
            buildUnitVisibilityMetadata()
        }
        val frame = PlayerObservationFrame(
            observation,
            committed,
            vision,
            knowledge,
            actionRevision,
            hasAdvanced,
            resolvedOwners,
            resolvedMeta.first,
            resolvedMeta.second,
            buildingRevision = buildingRevision,
            authorizedBuildingCells = bldKnow?.cells ?: emptySet(),
        )
        return projector.observe(frame)
    }

    /**
     * Read-only post-match full-map replay observation (`ENG-P018-004` / `ADR-015`).
     * Strictly throws if the match has not reached a terminal outcome, physically preventing
     * mid-match eliminated players (e.g. 2v2 eliminated teammate) from unlocking enemy fog.
     */
    fun observePostMatchFullMap(world: WorldHandle, viewerPlayerId: String): PlayerObservation {
        checkKnowledgeWorld(world)
        val input = checkNotNull(scenario)
        if (input.players.none { it.playerId == viewerPlayerId }) {
            throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        }
        if (!matchRules.isMatchFinished) {
            throw IllegalStateException("POST_MATCH_REPLAY_FORBIDDEN: Match is still ongoing (ADR-015)")
        }
        val observation = observe()
        val owners = IdentityHashMap<ActionResult, String>()
        (committedObservation?.actionResults.orEmpty() + observation.actionResults).forEach { result ->
            actionResultOwners[result]?.let { owners[result] = it }
        }
        val allBuildingCells = buildingTerrain?.cells ?: emptySet()
        val frame = PlayerObservationFrame(
            current = observation,
            committed = committedObservation,
            vision = null,
            knowledge = null,
            actionRevision = playerActionRevisions[viewerPlayerId] ?: 0L,
            hasAdvanced = hasAdvanced,
            resultOwners = owners,
            reclaimedOwners = units.values.filter { it.reclaimed }.associate { it.unitId to it.ownerPlayerId },
            nativeTransportPlacements = units.values.filter { it.nativeTransportPlacement }.mapTo(mutableSetOf()) { it.unitId },
            buildingRevision = allBuildingCells.hashCode().toLong(),
            authorizedBuildingCells = allBuildingCells,
        )
        return PlayerObservationProjector(world, input, viewerPlayerId).observe(frame)
    }

    internal fun projectorCacheHitsForTest(playerId: String): Long =
        playerObservationProjectors[playerId]?.cacheHits ?: 0L

    internal fun projectorFullProjectionsForTest(playerId: String): Long =
        playerObservationProjectors[playerId]?.fullProjections ?: 0L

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
        matchRules.resetCaches()
        matchRules.initializeMatchRuntime(nextScenario)
        aiControllers.clear()
        unitSkillPoliciesByPlayer.clear()
        aiActionSequence = 0L
        inAiBatchSubmission = false
        aiBatchDirtiedObservation = false
        clearStepBoardingIndex()
        aiStaticIntrospections = Collections.unmodifiableMap(
            nextScenario.unitDefinitions.mapValuesTo(LinkedHashMap(nextScenario.unitDefinitions.size)) { (_, def) ->
                def.aiIntrospection()
            },
        )
        aiInitialSpawnPointsByPlayer = computeInitialSpawnPointsByPlayer(nextScenario)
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
        for (player in nextScenario.players) {
            if (player.control == PlayerControl.AI) {
                aiControllers[player.playerId] = NoOpAiController
                NoOpAiController.onMatchStart(createAiMatchContext(world, nextScenario, player))
            }
        }
        return InitResult.Accepted(this)
    }

    internal fun invalidateObservation() {
        revision += 1
        if (inAiBatchSubmission) {
            aiBatchDirtiedObservation = true
        } else {
            latestObservation = null
        }
    }

    private fun recoverStalledMoves(
        map: MapDefinition,
        step: Long,
        passageWaiting: Set<String>,
        seaDepartureWaiting: Set<String>,
        repairBudget: PathWorkBudget,
    ) {
        for (unit in orderedUnits()) {
            val target = unit.moveTarget ?: continue
            if (!unit.alive || unit.carriedBy != null || unit.unitId in passageWaiting || unit.unitId in seaDepartureWaiting) continue
            if (unit.cohortEscortYielding) continue
            val stalled = unit.stalledRouteTicks
            val movingContact = unit.hardContactLimitedTicks
            val waitingForRoute = unit.landingMember?.claimed != null && unit.pathPoints.isEmpty()
            if (waitingForRoute && !steps.current.movePlanning.pending(unit.unitId) && unit.landingMember!!.group.repairDue(step)) {
                scheduleManeuverRepair(unit, target, ManeuverRepair.CONTACT)
            }
            var cachedContacts: List<MutableUnit>? = null
            fun lazyContacts(): List<MutableUnit> = cachedContacts ?: routeContacts(unit).also { cachedContacts = it }
            val sustainedContact = unit.followsManeuverRoute &&
                movingContact >= ROUTE_RETRY_TICKS && lazyContacts().isNotEmpty()
            val limited = if (sustainedContact) movingContact else stalled
            val fastStallCandidate = stalled >= FAST_STALL_TICKS &&
                unit.terrainCorrectionTime > 0.0 &&
                unit.terrainOnlyStall &&
                step >= unit.repairBackoffStep &&
                !steps.current.movePlanning.pending(unit.unitId)
            val fastStallEligible = fastStallCandidate && lazyContacts().none { other ->
                other.moveTarget != null && other.speed > 0.05 * UnitLocomotion.movement(other).moveSpeed
            }
            val periodicRetry = limited > 0 && limited % ROUTE_RETRY_TICKS == 0L
            val retry = (periodicRetry && (!unit.terrainOnlyStall || step >= unit.repairBackoffStep)) || fastStallEligible
            val checkWall = unit.wallRepairDue(step)
            if (!retry && !checkWall) continue
            val lmFlow = unit.landingMember
            if (trafficSeparationEnabled && lmFlow != null && lmFlow.claimed == null &&
                lmFlow.group.flowFieldEligible &&
                steps.current.flowFields.activeFieldCount() > 0 &&
                steps.current.flowFields.hasValidGuidanceFor(unit, planningTerrainFor(unit, map))
            ) continue
            if ((checkWall || (stalled >= ROUTE_RETRY_TICKS || fastStallEligible) && unit.terrainCorrectionTime > 0) &&
                unit.landingMember != null && unit.definition.movementCollision is MovementCollisionShape.Circle &&
                unit.pathPoints.isNotEmpty() && repairBudget.take(1 + unit.routeOccupantIds.size)
            ) {
                val pose = unit.position
                val mid = Position(
                    (kotlin.math.floor(pose.x / map.tileWidth) + 0.5) * map.tileWidth,
                    (kotlin.math.floor(pose.y / map.tileHeight) + 0.5) * map.tileHeight,
                )
                val next = unit.pathPoints.first()
                val terrain = planningTerrainFor(unit, map)
                val hull = HullRoute.forUnit(unit, map)
                val occupancy = routeOccupancy(unit)
                fun fits(from: Position, to: Position): Boolean {
                    val tiles = kotlin.math.ceil(
                        maxOf(
                            kotlin.math.abs(to.x - from.x) / map.tileWidth,
                            kotlin.math.abs(to.y - from.y) / map.tileHeight,
                        ),
                    ).toInt()
                    return repairBudget.take(1 + tiles.coerceAtMost(MOVE_PLANNING_WORK_PER_STEP) + unit.routeOccupantIds.size) &&
                        continuationFits(terrain, from, to, unit.heading, hull, routeRadius(unit), occupancy)
                }
                val bend = if (fits(pose, next)) null else {
                    val x = next.x.coerceIn(pose.x - map.tileWidth, pose.x + map.tileWidth)
                    val y = next.y.coerceIn(pose.y - map.tileHeight, pose.y + map.tileHeight)
                    listOf(mid, Position(pose.x, y), Position(x, pose.y)).firstOrNull {
                        it != pose && it != next && fits(pose, it) && fits(it, next)
                    }
                }
                if (bend != null) {
                    unit.nav = unit.nav.prependWaypoints(listOf(bend), resetLocalSegment = true)
                    unit.resetLocalProgress(clearAvoidHeading = true)
                    continue
                }
            }
            if (!retry) continue
            val nativeDeparture = FactoryExit.isNativeSeaDeparture(unit)
            val headTask = unit.tasks.firstOrNull()
            val move = headTask?.takeIf {
                it.kind == UnitTaskKind.MOVE || (it.kind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null)
            }
            val workTask = headTask?.takeIf {
                it.kind == UnitTaskKind.BUILD || it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM
            }
            if (nativeDeparture && unit.birthRemaining > 0f || (!nativeDeparture && move == null && workTask == null)) continue
            if (workTask != null && !nativeDeparture) {
                val layer = UnitContact.layer(unit)
                val blockers = if (layer != null) {
                    val scanR = unit.definition.movementCollision.boundingRadius * 4.5 + 32.0
                    spatialIndex.queryBounds(
                        SpatialLayer.fromContact(layer),
                        unit.position.x - scanR, unit.position.x + scanR,
                        unit.position.y - scanR, unit.position.y + scanR,
                    ).filter {
                        it.unitId != unit.unitId && knowsRouteOccupant(unit, it) &&
                            (it.moveTarget == null || UnitContact.inContact(unit, it))
                    }
                } else emptyList()
                val occupancy = UnitContact.routeAround(unit, blockers)
                val blockerIds = blockers.map { it.unitId }
                val workRange = unit.definition.builder?.range?.toDouble()?.let { base ->
                    val targetUnit = workTask.targetUnitId?.let { units[it] }
                    val bonus = if (targetUnit?.definition?.production?.exitProfile == FactoryExitProfile.NATIVE_SEA) 110.0 else 0.0
                    base + bonus
                } ?: 0.0
                val res = resolveBudgetedTacticalRoute(
                    unit = unit,
                    map = map,
                    actionId = workTask.actionId,
                    atStep = workTask.atStep,
                    target = target,
                    reason = PathSearchReason.ROUTE_REPAIR,
                    executionStep = step,
                    targetRange = workRange,
                    occupancy = occupancy,
                    occupantIds = blockerIds,
                    isRepair = true,
                    budgetOverride = repairBudget,
                    unreachablePolicy = TacticalUnreachablePolicy.SILENT_IGNORE,
                )
                if (res is TacticalRouteResolution.Ready && res.points != unit.pathPoints) {
                    unit.adoptRoute(
                        res.points,
                        commands.logicalRouteTarget(unit, target),
                        plannedKnowledgeRevision(unit),
                        plannedBuildingRevision(unit),
                        blockerIds,
                    )
                }
                continue
            }
            if (unit.followsManeuverRoute || !nativeDeparture && move != null) {
                if (unit.lastManeuverContactRepair != step) {
                    if (fastStallEligible || (periodicRetry && unit.terrainCorrectionTime > 0.0)) {
                        val failures = unit.repairConsecutiveFailures.coerceAtMost(2)
                        val backoff = FAST_STALL_TICKS shl failures
                        unit.updateNavigation {
                            it.recordRepairBackoff(
                                backoffUntilStep = step + backoff,
                                nextConsecutiveFailures = (unit.repairConsecutiveFailures + 1).coerceAtMost(4),
                            )
                        }
                    }
                    scheduleManeuverRepair(unit, target, ManeuverRepair.CONTACT)
                }
                continue
            }
            val actionId = move?.actionId ?: checkNotNull(unit.originMoveId)
            val atStep = if (move == null) unit.originAtStep else move.atStep
            val occupants = lazyContacts()
            val occupantIds = occupants.map { it.unitId }
            val occupancy = UnitContact.routeAround(unit, occupants)
            val res = resolveBudgetedTacticalRoute(
                unit = unit,
                map = map,
                actionId = actionId,
                atStep = atStep,
                target = target,
                reason = PathSearchReason.ROUTE_REPAIR,
                executionStep = step,
                occupancy = occupancy,
                occupantIds = occupantIds,
                isRepair = true,
                budgetOverride = repairBudget,
                unreachablePolicy = TacticalUnreachablePolicy.STALL_MOVE_GUARDED,
            )
            when (res) {
                TacticalRouteResolution.Pending -> Unit
                is TacticalRouteResolution.Unreachable -> {
                    if (nativeDeparture) continue
                    if (stalled < ROUTE_FAILURE_TICKS) continue
                    unit.taskQueue = unit.taskQueue.pop()
                    unit.cancelRoute()
                    pendingEvents += Event("movement-cancelled", unit.unitId)
                    pendingEvents += Event("path-unreachable", unit.unitId)
                }
                is TacticalRouteResolution.Ready -> {
                    if (res.points != unit.pathPoints) {
                        unit.adoptRoute(
                            res.points,
                            commands.logicalRouteTarget(unit, target),
                            plannedKnowledgeRevision(unit),
                            plannedBuildingRevision(unit),
                            occupantIds,
                        )
                    }
                }
            }
        }
    }

    private fun knowsRouteOccupant(unit: MutableUnit, other: MutableUnit): Boolean =
        other.ownerPlayerId == unit.ownerPlayerId || matchRules.isVisibleTo(unit.ownerPlayerId, other.position, other.nativeTransportPlacement)

    private fun routeContacts(unit: MutableUnit): List<MutableUnit> {
        val layer = UnitContact.layer(unit) ?: return emptyList()
        val r = unit.definition.movementCollision.boundingRadius + 1.0
        return spatialIndex.queryBounds(
            SpatialLayer.fromContact(layer),
            unit.position.x - r, unit.position.x + r,
            unit.position.y - r, unit.position.y + r,
        ).filter { it.unitId != unit.unitId && knowsRouteOccupant(unit, it) && UnitContact.inContact(unit, it) }
    }

    private fun scheduleManeuverRepair(unit: MutableUnit, target: Position, reason: ManeuverRepair) {
        val original = checkNotNull(unit.originMoveId)
        val action = MoveAction(original, unit.ownerPlayerId, unit.unitId, target, world, unit.originAtStep)
        steps.current.movePlanning.repair(action, reason)
    }

    internal fun routeOccupancy(unit: MutableUnit, includeMoving: Boolean = false): RouteOccupancy? {
        if (unit.routeOccupantIds.isEmpty()) return null
        val visible = unit.routeOccupantIds.mapNotNull { id ->
            units[id]?.takeIf {
                knowsRouteOccupant(unit, it) &&
                    (includeMoving || unit.definition.movementCollision !is MovementCollisionShape.Circle || it.moveTarget == null)
            }
        }
        return UnitContact.routeAround(unit, visible)
    }

    private fun prepareRouteSuccessors(map: MapDefinition, stepIndex: Long, samples: MutableList<RouteContinuationSample>?) {
        var budget = routePreparationBudget(stepIndex)
        val handoffDistance = checkNotNull(scenario?.movementContract).pathPointRadius
        val readyIn = 40.0
        val candidates = orderedUnits().mapNotNull { unit ->
            if (!preparesRouteSuccessor(unit) || unit.routeContinuation?.ready == true) return@mapNotNull null
            val movement = UnitLocomotion.movement(unit)
            val speed = UnitLocomotion.effectiveMaximumSpeed(unit, movement)
            if (speed <= 0.0) return@mapNotNull null
            val remaining = (kotlin.math.sqrt(ScreenPlane.distanceSquared(unit.position, unit.pathPoints.first())) -
                handoffDistance).coerceAtLeast(0.0)
            val remainingTicks = remaining / speed
            (unit to remainingTicks).takeIf { remainingTicks <= readyIn }
        }.sortedWith(compareBy<Pair<MutableUnit, Double>> { it.second }.thenBy { it.first.updateKey })
        for ((unit, remaining) in candidates) {
            val continuation = requestRouteContinuation(unit, stepIndex, remaining, samples)
            if (budget <= 0) continue
            budget--
            val terrain = planningTerrainFor(unit, map)
            val hull = HullRoute.forUnit(unit, map)
            val start = if (continuation.waiting) Transport.queryPosition(unit, map) else continuation.anchor
            val incoming = if (continuation.waiting) unit.heading
            else (hull as? RectangularDeparture)?.headingTowards(unit.position, start, unit.heading) ?: unit.heading
            if (continuationFits(terrain, start, continuation.successor, incoming, hull, routeRadius(unit), routeOccupancy(unit))) {
                unit.updateNavigation { it.withRouteContinuation(continuation.copy(ready = true)) }
                recordRouteContinuation(samples, stepIndex, unit, continuation, remaining, RouteContinuationStage.READY)
            }
        }
    }

    private fun requestRouteContinuation(
        unit: MutableUnit,
        step: Long,
        estimate: Double,
        samples: MutableList<RouteContinuationSample>?,
    ): RouteContinuation {
        unit.routeContinuation?.let { return it }
        val continuation = RouteContinuation(unit.pathPoints[0], unit.pathPoints[1])
        unit.updateNavigation { it.withRouteContinuation(continuation) }
        recordRouteContinuation(samples, step, unit, continuation, estimate, RouteContinuationStage.REQUESTED)
        return continuation
    }

    private fun recordRouteContinuation(
        samples: MutableList<RouteContinuationSample>?,
        step: Long,
        unit: MutableUnit,
        continuation: RouteContinuation,
        remaining: Double,
        stage: RouteContinuationStage,
    ) {
        samples?.add(
            RouteContinuationSample(
                step,
                unit.unitId,
                checkNotNull(unit.originMoveId),
                continuation.anchor,
                continuation.successor,
                remaining,
                stage,
            ),
        )
    }

    private fun continuationFits(
        terrain: PlanningTerrain,
        start: Position,
        target: Position,
        heading: Double,
        hull: HullRoute?,
        radius: Double,
        occupancy: RouteOccupancy? = null,
    ): Boolean {
        val arrival = if (hull == null) {
            if (!PlanningSegmentClearance.allows(terrain, start, target, radius)) return false
            heading
        } else hull.arrival(HullTerrainGrid.authorized(terrain), start, target, heading) ?: return false
        return occupancy?.allows(start, target, heading, arrival) != false
    }

    private fun preparesRouteSuccessor(unit: MutableUnit): Boolean =
        unit.alive && unit.carriedBy == null && unit.attachment == null && unit.birthRemaining == 0f &&
            !unit.followsManeuverRoute && unit.motionContract?.preparesRouteSuccessor == true && unit.pathPoints.size > 1 &&
            UnitLocomotion.movement(unit).type != MovementType.AIR

    internal val navigationSubsystem: NavigationSubsystem = object : NavigationSubsystem {
        override val spatialIndex: WorldSpatialIndex get() = this@SimulationContext.spatialIndex
        override val flowFields: ChunkedFlowFieldAdapter get() = this@SimulationContext.flowFields
        override val navigationGuidance: NavigationGuidance get() = this@SimulationContext.flowFields
        override val landingOccupancy: LandingOccupancy get() = this@SimulationContext.steps.current.landingOccupancy

        override fun authorizedTerrain(unit: MutableUnit, map: MapDefinition): AuthorizedNavigationTerrain =
            this@SimulationContext.planningTerrainFor(unit, map)
    }

    private val movementHost = object : UnitMovementHost {
        override val activeWorld: WorldHandle get() = this@SimulationContext.world
        override val simulationTime: Double get() = this@SimulationContext.simulationTime
        override val movementContract: MovementContract get() = checkNotNull(this@SimulationContext.scenario?.movementContract)
        override val trafficSeparationEnabled: Boolean get() = this@SimulationContext.trafficSeparationEnabled
        override val units: Map<String, MutableUnit> get() = this@SimulationContext.units
        override val spatialIndex: WorldSpatialIndex get() = this@SimulationContext.spatialIndex
        override val landingOccupancy: LandingOccupancy get() = this@SimulationContext.steps.current.landingOccupancy
        override val navigationGuidance: NavigationGuidance get() = this@SimulationContext.flowFields
        override val buildingTerrain: DynamicBuildingGrid? get() = this@SimulationContext.buildingTerrain
        override val pendingEvents: MutableList<Event> get() = this@SimulationContext.pendingEvents
        override val steeringFaultHook: ((MutableUnit) -> Unit)? get() = this@SimulationContext.steeringFaultHook

        override fun unitActionHead(unit: MutableUnit): PendingUnitAction? =
            this@SimulationContext.matchRules.unitActionHead(unit)

        override fun logicalRouteTarget(unit: MutableUnit, fallback: Position): Position =
            this@SimulationContext.commands.logicalRouteTarget(unit, fallback)

        override fun planningTerrainFor(unit: MutableUnit, map: MapDefinition): PlanningTerrain =
            this@SimulationContext.planningTerrainFor(unit, map)

        override fun routeRadius(unit: MutableUnit): Double =
            this@SimulationContext.routeRadius(unit)

        override fun routeOccupancy(unit: MutableUnit, includeMoving: Boolean): RouteOccupancy? =
            this@SimulationContext.routeOccupancy(unit, includeMoving)

        override fun continuationFits(
            terrain: PlanningTerrain,
            start: Position,
            target: Position,
            heading: Double,
            hull: HullRoute?,
            radius: Double,
            occupancy: RouteOccupancy?,
        ): Boolean = this@SimulationContext.continuationFits(terrain, start, target, heading, hull, radius, occupancy)

        override fun scheduleManeuverRepair(unit: MutableUnit, target: Position, reason: ManeuverRepair) =
            this@SimulationContext.scheduleManeuverRepair(unit, target, reason)

        override fun landingSitesFor(group: GroupMoveRequest, map: MapDefinition): SharedLandingSites? =
            this@SimulationContext.landingSitesFor(group, map)

        override fun preparesRouteSuccessor(unit: MutableUnit): Boolean =
            this@SimulationContext.preparesRouteSuccessor(unit)

        override fun onMotionArrivalCompleted(unit: MutableUnit, completedMoveId: String?) =
            this@SimulationContext.commands.onMotionArrivalCompleted(unit, completedMoveId)

        override fun requestRouteContinuation(
            unit: MutableUnit,
            step: Long,
            estimate: Double,
            samples: MutableList<RouteContinuationSample>?,
        ): RouteContinuation = this@SimulationContext.requestRouteContinuation(unit, step, estimate, samples)

        override fun recordRouteContinuation(
            samples: MutableList<RouteContinuationSample>?,
            step: Long,
            unit: MutableUnit,
            continuation: RouteContinuation,
            remaining: Double,
            stage: RouteContinuationStage,
        ) = this@SimulationContext.recordRouteContinuation(samples, step, unit, continuation, remaining, stage)

        override fun knowsRouteOccupant(unit: MutableUnit, other: MutableUnit): Boolean =
            this@SimulationContext.knowsRouteOccupant(unit, other)

        override fun canDisplaceInContact(unit: MutableUnit): Boolean =
            this@SimulationContext.canDisplaceInContact(unit)

        override fun isVisibleTo(playerId: String, storedPosition: Position, nativeTransportPlacement: Boolean): Boolean =
            this@SimulationContext.matchRules.isVisibleTo(playerId, storedPosition, nativeTransportPlacement)

        override fun isParkedPeer(mover: MutableUnit, other: MutableUnit): Boolean =
            this@SimulationContext.isParkedPeer(mover, other)

        override fun blockAtMapBoundary(unit: MutableUnit) =
            this@SimulationContext.blockAtMapBoundary(unit)

        override fun approachSpeed(current: Double, target: Double, maxDelta: Double): Double =
            approach(current, target, maxDelta)

        override fun isUnitReadyForMotion(unit: MutableUnit): Boolean =
            BuildingWork.isReady(unit)

        override fun isMovementActionLocked(unit: MutableUnit): Boolean =
            CustomUnitActions.movementLocked(unit, this@SimulationContext.matchRules.unitActionHead(unit))

        override fun isNativeSeaDeparture(unit: MutableUnit): Boolean =
            FactoryExit.isNativeSeaDeparture(unit)

        override fun combatWeaponRange(unit: MutableUnit): Double? =
            UnitCombat.profile(unit)?.attackRange

        override fun recordMotionGate(unit: MutableUnit, active: Boolean) =
            Transport.recordMotionGate(unit, active)

        override fun isLoadingPairAtContact(pusher: MutableUnit, blocker: MutableUnit): Boolean =
            Transport.isLoadingPairAtContact(pusher, blocker, this@SimulationContext.units)

        override fun limitAttachmentTurn(
            unit: MutableUnit,
            map: MapDefinition,
            headingBefore: Double,
            terrainHeading: Double,
        ): Double = UnitAttachments.limitTurn(this@SimulationContext.units, unit, map, headingBefore, terrainHeading)

        override fun limitAttachmentTranslation(
            unit: MutableUnit,
            map: MapDefinition,
            candidate: Position,
        ): Position = UnitAttachments.limitTranslation(this@SimulationContext.units, unit, map, candidate)

        override fun synchronizeAttachmentChildren(unit: MutableUnit) =
            UnitAttachments.synchronizeAdjustedChildren(this@SimulationContext.units, unit)

        override fun recordSeparationIntervention() {
            this@SimulationContext.steps.current.separationInterventions++
        }
    }

    private fun updateUnit(
        unit: MutableUnit,
        map: MapDefinition,
        delta: Double,
        executionStep: Long,
        step: CandidateStep,
        passageWaiting: Boolean,
        departureWaiting: Boolean,
    ) {
        navigationSubsystem.advanceUnit(
            host = movementHost,
            unit = unit,
            map = map,
            delta = delta,
            executionStep = executionStep,
            movePlanning = step.state.movePlanning,
            pendingFlowStart = step.state.pendingFlowStart,
            translations = step.translations,
            motionSamples = step.motionSamples,
            routeContinuationSamples = step.routeContinuationSamples,
            passageWaiting = passageWaiting,
            departureWaiting = departureWaiting,
        )
    }

    private fun isParkedPeer(mover: MutableUnit, other: MutableUnit): Boolean =
        other.landingMember?.let { it.parked && it.group === mover.landingMember?.group } == true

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

    private fun canDisplaceInContact(unit: MutableUnit): Boolean {
        val movement = UnitLocomotion.movement(unit)
        return unit.birthRemaining == 0f &&
            BuildingWork.isReady(unit) && movement.moveSpeed > 0.0 && movement.type != MovementType.NONE &&
            !unit.constructionWorking && unit.spiderBlink == null &&
            !CustomUnitActions.movementLocked(unit, matchRules.unitActionHead(unit)) &&
            unit.transportState?.unloading != true &&
            !isUnitBoardingFast(unit)
    }

    private fun blockAtMapBoundary(unit: MutableUnit) {
        unit.speed = 0.0
        unit.flightVelocity = Position(0.0, 0.0)
        unit.angularVelocity = 0.0
        unit.cancelRoute()
        unit.movementState = MovementState.BLOCKED
        pendingEvents += Event("movement-boundary-blocked", unit.unitId)
    }

    internal fun materializeRetainedSnapshotsBeforeInPlaceMutation() {
        if (inAiBatchSubmission) return
        val state = steps.current
        // Never drain `deferredWindow*` or replace a `:deferred:` placeholder here: its payload supplier is
        // stateless/empty, and any deferred events/projectiles/sounds must remain intact until a real external
        // `observe()` or a rendering-frame `CandidateStep.publish(materializeObservation = true)` merges them.
        if (state.committedObservation?.sampleId?.contains(":deferred:") != true) {
            committedObservation?.ensureMaterialized()
        }
        latestObservation?.ensureMaterialized()
        if (state.unmaterializedObservations.isNotEmpty()) {
            val pending = state.unmaterializedObservations.toList()
            state.unmaterializedObservations.clear()
            for (obs in pending) {
                obs.ensureMaterialized()
            }
        }
    }

    private fun recordObservation(): Observation {
        val state = steps.current
        val wasDeferredPlaceholder = state.committedObservation?.sampleId?.contains(":deferred:") == true
        if (wasDeferredPlaceholder) {
            val hasBetweenStepPending = pendingEvents.isNotEmpty() ||
                pendingActionResults.isNotEmpty() ||
                pendingProjectileEvents.isNotEmpty() ||
                state.pendingSoundTriggers.isNotEmpty()
            val settledCommitted = makeObservation(
                observedStep = stepIndex,
                observedTime = simulationTime,
                advanced = hasAdvanced,
                observedRevision = revision,
                includeDeferredWindow = true,
                includeCurrentPending = false,
            )
            committedObservation = settledCommitted
            val built = if (hasBetweenStepPending) {
                makeObservation(
                    observedStep = stepIndex,
                    observedTime = simulationTime,
                    advanced = hasAdvanced,
                    observedRevision = revision,
                    includeDeferredWindow = false,
                    includeCurrentPending = true,
                )
            } else {
                settledCommitted
            }
            latestObservation = built
            return built
        }
        val built = makeObservation(stepIndex, simulationTime, hasAdvanced, revision)
        latestObservation = built
        return built
    }

    private fun makeObservation(
        observedStep: Long,
        observedTime: Double,
        advanced: Boolean,
        observedRevision: Long,
        includeDeferredWindow: Boolean = true,
        includeCurrentPending: Boolean = true,
        drainDeferredWindow: Boolean = true,
        registerUnmaterialized: Boolean = true,
    ): Observation {
        val currentScenario = checkNotNull(scenario)
        val capturedState = steps.current
        val deferredEvents = if (includeDeferredWindow && capturedState.deferredWindowEvents.isNotEmpty()) {
            capturedState.deferredWindowEvents.toList().also {
                if (drainDeferredWindow) capturedState.deferredWindowEvents.clear()
            }
        } else emptyList()
        val deferredResults = if (includeDeferredWindow && capturedState.deferredWindowActionResults.isNotEmpty()) {
            capturedState.deferredWindowActionResults.toList().also {
                if (drainDeferredWindow) capturedState.deferredWindowActionResults.clear()
            }
        } else emptyList()
        val deferredProjEvents = if (includeDeferredWindow && capturedState.deferredWindowProjectileEvents.isNotEmpty()) {
            capturedState.deferredWindowProjectileEvents.toList().also {
                if (drainDeferredWindow) capturedState.deferredWindowProjectileEvents.clear()
            }
        } else emptyList()

        val mergedEvents = when {
            deferredEvents.isEmpty() -> if (includeCurrentPending) pendingEvents.toList() else emptyList()
            !includeCurrentPending || pendingEvents.isEmpty() -> deferredEvents
            else -> deferredEvents + pendingEvents
        }
        val mergedActionResults = when {
            deferredResults.isEmpty() -> if (includeCurrentPending) pendingActionResults.toList() else emptyList()
            !includeCurrentPending || pendingActionResults.isEmpty() -> deferredResults
            else -> deferredResults + pendingActionResults
        }
        val mergedProjectileEvents = when {
            deferredProjEvents.isEmpty() -> if (includeCurrentPending) pendingProjectileEvents.toList() else emptyList()
            !includeCurrentPending || pendingProjectileEvents.isEmpty() -> deferredProjEvents
            else -> deferredProjEvents + pendingProjectileEvents
        }
        val timedSounds: List<Pair<Long, SoundTriggerObservation>>?
        val mergedSounds: List<SoundTriggerObservation>
        val hasDeferredSounds = includeDeferredWindow && capturedState.deferredWindowSoundTriggers.isNotEmpty()
        val currentSounds = if (includeCurrentPending) capturedState.pendingSoundTriggers else emptyList()
        if (!hasDeferredSounds) {
            timedSounds = null
            mergedSounds = currentSounds.toList()
        } else {
            val combined = ArrayList<Pair<Long, SoundTriggerObservation>>(
                capturedState.deferredWindowSoundTriggers.size + currentSounds.size,
            )
            combined.addAll(capturedState.deferredWindowSoundTriggers)
            for (trigger in currentSounds) {
                combined.add(observedStep to trigger)
            }
            if (drainDeferredWindow) {
                capturedState.deferredWindowSoundTriggers.clear()
            }
            timedSounds = Collections.unmodifiableList(combined)
            mergedSounds = combined.map { it.second }
        }
        val gen = worldGeneration
        lateinit var obsRef: Observation
        val ledger = capturedState.productionLedger
        val lazyCombat = currentScenario.combatContract?.let {
            CombatObservation(capturedState.combatFrame, capturedState.nextObjectId) {
                checkNotNull(obsRef.ensureMaterialized().combat).weapons
            }
        }
        val lazyEconomy = ledger?.let {
            EconomyObservation(it.rawPreciseBalances) {
                checkNotNull(obsRef.ensureMaterialized().economy)
            }
        }
        val lazyProduction = ledger?.let {
            ProductionObservation(capturedState.lastBirthSerial) {
                checkNotNull(obsRef.ensureMaterialized().production).units
            }
        }
        val lazyUpgrades = capturedState.ordinaryUpgrades?.let {
            UpgradeObservation {
                checkNotNull(obsRef.ensureMaterialized().upgrades).queues
            }
        }
        val lazyConstruction = if (MatchRuleEngine.constructionNamespaceEnabled(currentScenario)) {
            ConstructionObservation(capturedState.buildingWork.clock) {
                checkNotNull(obsRef.ensureMaterialized().construction)
            }
        } else null

        obsRef = Observation(
            sampleId = "${currentScenario.scenarioId}:$gen:${if (advanced) "step$observedStep" else "initial"}:$observedRevision",
            worldId = "${currentScenario.scenarioId}:$gen",
            scenarioId = currentScenario.scenarioId,
            stepIndex = observedStep,
            simulationTime = observedTime,
            events = mergedEvents,
            actionResults = mergedActionResults,
            projectileEvents = mergedProjectileEvents,
            soundTriggers = mergedSounds,
            combat = lazyCombat,
            economy = lazyEconomy,
            production = lazyProduction,
            upgrades = lazyUpgrades,
            construction = lazyConstruction,
            timedSoundTriggers = timedSounds,
            matchOutcome = capturedState.matchRuntime?.observe(),
        ) {
            buildWorldObservationPayload(currentScenario, capturedState, observedTime)
        }
        if (registerUnmaterialized) {
            capturedState.unmaterializedObservations.removeAll { it.isMaterialized }
            capturedState.unmaterializedObservations += obsRef
        }
        return obsRef
    }

    private fun buildWorldObservationPayload(
        currentScenario: Scenario,
        capturedState: StepState,
        observedTime: Double,
    ): LazyObservationPayload {
        materializedObservationCount++
        val stateUnits = capturedState.units
        val ordered = stateUnits.values
        val ledger = capturedState.productionLedger
        fun actionQueueFor(unit: MutableUnit): List<PendingUnitAction> =
            if (unit.definition.production != null) checkNotNull(ledger).actionQueue(unit.unitId)
            else unit.customActionState.queue

        val unitObs = ordered.filter { !it.reclaimed }.sortedBy { it.unitId }.map { unit ->
            val attachments = UnitAttachments.overview(capturedState, unit)
            UnitObservation(
                unitId = unit.unitId,
                ownerPlayerId = unit.ownerPlayerId,
                typeId = unit.typeId,
                position = unit.position,
                heading = unit.heading,
                speed = unit.speed,
                angularVelocity = unit.angularVelocity,
                moveTarget = unit.moveTarget,
                pathPoints = immutable(unit.pathPoints),
                movementState = unit.movementState,
                health = unit.health,
                maxHealth = unit.definition.maximumHealth,
                shield = unit.definition.shield?.let { ShieldObservation(unit.shield, it.maximum, unit.shieldDisplayDamage) },
                energy = unit.definition.energy?.let { EnergyObservation(unit.energy, it.maximum, unit.energyRecharging) },
                unitActions = attachments?.let { UnitAttachments.observe(capturedState, unit, it, observedTime) }
                    ?: NuclearOrdnance.observe(unit, nukesEnabled = currentScenario.nukesEnabled)
                    ?: CustomUnitActions.observe(unit, capturedState.actionClock, currentScenario, actionQueueFor(unit), observedTime),
                nuclearDoors = unit.definition.nuclearSilo?.let { unit.ordnance.doors },
                attachment = unit.attachment?.let {
                    AttachedUnitObservation(it.parentId, it.slot.number, checkNotNull(unit.definition.attachmentModule).empty)
                },
                attachmentOverview = attachments,
                factoryRally = unit.factoryRally.takeIf { unit.definition.production?.rallyEnabled == true && unit.alive },
                submarine = if (SubmarineMotion.isSubmersible(unit.definition)) SubmarineObservation(
                    unit.submarineSurfaceIntent,
                    unit.submarineVerticalSpeed,
                    UnitLocomotion.isSubmerged(unit),
                    unit.submarineSurfacePresentation,
                    UnitLocomotion.movement(unit).moveSpeed,
                    if (unit.definition.combat != null) UnitCombat.range(unit) else 0.0,
                ) else null,
                amphibiousJet = AmphibiousJetMotion.observation(unit, currentScenario.map),
                carriedBy = unit.carriedBy,
                transport = Transport.observe(unit, stateUnits),
                transportExit = unit.transportExit,
                alive = unit.alive,
                attackTargetId = when (unit.tasks.firstOrNull()?.kind) {
                    UnitTaskKind.PATROL -> unit.primaryCombatTargetId
                    UnitTaskKind.ATTACK_MOVE, UnitTaskKind.GUARD -> unit.tacticalCombatTargetId
                    else -> unit.attackCommand?.targetUnitId
                },
                turretHeading = unit.combat?.turretHeading ?: unit.heading,
                cooldown = unit.combat?.cooldown,
                height = unit.height,
                pointDefense = unit.pointDefense?.let { PointDefenseObservation(it.energy, it.exhausted) },
                tasks = unit.tasks,
                moveArrival = unit.moveArrival,
                cohortEscortYielding = unit.cohortEscortYielding,
                constructionProgress = unit.constructionProgress,
                mechPose = MechMotion.pose(unit),
                waterPose = if (unit.definition.movement.type == MovementType.WATER && unit.definition.fixedUnderwaterTarget == null)
                    WaterPose(unit.bodyReversing, unit.sinkSpeed, unit.waterSettled) else null,
                hoverPose = if (unit.definition.movement.hover != null) HoverPose(unit.flightVelocity, unit.heightPhase) else null,
                flightPose = if (unit.definition.movement.type == MovementType.AIR && unit.amphibiousState == null) FlightPose(
                    unit.flightVelocity,
                    unit.height,
                    unit.heightPhase,
                    unit.rotorPhase,
                    ScreenPlane.normalize(unit.heading + unit.rotorPhase),
                    unit.rotorHeightOffset,
                    if (unit.definition.afterburn != null || BomberRules.supports(unit.definition)) FlightFallPose(
                        unit.sinkSpeed,
                        unit.flightLanded,
                        unit.flightLandedInWater,
                        unit.waterSettled,
                    ) else null,
                ) else null,
                constructionTargetId = unit.tasks.firstOrNull()?.takeIf {
                    unit.alive && unit.constructionWorking && (it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM) &&
                        stateUnits[it.targetUnitId]?.alive == true
                }?.targetUnitId,
            )
        }

        val reclaimedUnitIds = if (currentScenario.maintenanceContract != null ||
            currentScenario.unitDefinitions.values.any { it.maintenance != null }
        ) ordered.filter { unit -> unit.reclaimed }.map { unit -> unit.unitId }.sorted() else null

        val projectileObs = capturedState.projectiles.map(combat::projectileObservation)
        val economyObs = ledger?.observe()
        val incomeObs = ordered.filter { it.definition.income != null }.map {
            IncomeStateObservation(it.unitId, it.incomeElapsed)
        }
        val upgradesObs = capturedState.ordinaryUpgrades?.observe(checkNotNull(ledger))
        val constructionObs = if (MatchRuleEngine.constructionNamespaceEnabled(currentScenario)) ConstructionObservation(
            capturedState.buildingWork.clock,
            ordered.filter { it.unitId.startsWith(CONSTRUCTED_UNIT_PREFIX) }.map {
                ConstructedBuildingObservation(it.unitId, checkNotNull(it.objectId), it.updateKey, it.constructionProgress)
            },
            ordered.filter { !it.reclaimed && (it.definition.builder != null || it.definition.maintenance != null) }.map {
                ConstructionWorkerObservation(
                    it.unitId,
                    it.constructionElapsed,
                    it.constructionRetryTime,
                    it.constructionPreparation,
                    it.constructionWorking,
                    it.previousWorkTargetActive,
                    it.singleNodePathCount,
                    it.logicalRequestX,
                    it.logicalRequestY,
                    it.movementRequested,
                    Collections.unmodifiableList(it.pendingPathNodeCounts.toList()),
                    Collections.unmodifiableList(it.consumedPathNodeCounts.toList()),
                    it.qBeforeDispatch,
                )
            },
            capturedState.buildingWork.nonces,
        ) else null

        val productionObs = ledger?.let {
            ProductionObservation(
                capturedState.lastBirthSerial,
                ordered.mapNotNull { unit ->
                    unit.producerId?.let { producer ->
                        ProducedUnitObservation(unit.unitId, checkNotNull(unit.objectId), unit.updateKey, producer, unit.birthRemaining)
                    }
                },
            )
        }

        val combatObs = currentScenario.combatContract?.let {
            CombatObservation(
                capturedState.combatFrame,
                capturedState.nextObjectId,
                ordered.flatMap { unit ->
                    val slots = unit.namedWeaponSlots
                    if (slots != null) {
                        val assembly = checkNotNull(unit.definition.combat).weaponAssembly
                        val assembled = assembly.slots
                        List(slots.size) { i ->
                            NamedWeaponRuntime.observationSlot(unit, assembly, assembled[i], slots[i])
                        }
                    } else listOfNotNull(
                        unit.combat?.let {
                            UnitWeaponObservation(
                                unit.unitId,
                                checkNotNull(unit.objectId),
                                it.randomCounter,
                                it.offset,
                                it.targetId,
                                it.angularVelocity,
                                OrdinaryWeapon.pivot(unit),
                                OrdinaryWeapon.muzzle(unit),
                                it.cooldown,
                                it.oddShot,
                                idle = WeaponIdleObservation(
                                    it.idleBaseHeading,
                                    it.idleTimer,
                                    it.idleOffset,
                                    it.idleDirection,
                                    it.idleReached,
                                    it.idleHold,
                                ),
                            )
                        },
                    )
                },
            )
        }

        return LazyObservationPayload(
            units = unitObs,
            projectiles = projectileObs,
            combat = combatObs,
            economy = economyObs,
            production = productionObs,
            upgrades = upgradesObs,
            construction = constructionObs,
            incomeStates = incomeObs,
            reclaimedUnitIds = reclaimedUnitIds,
        )
    }
}

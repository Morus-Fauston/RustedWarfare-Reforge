package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NautilusRules
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import com.rustedwarfare.reforge.core.navigation.PathSearchSample
import com.rustedwarfare.reforge.core.navigation.PlanningWorkSample
import com.rustedwarfare.reforge.core.knowledge.*
import java.util.IdentityHashMap
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

internal data class AutomaticKnowledgeCommit(
    val stores: Map<String, PlayerTerrainKnowledge>,
    val views: Map<String, VisionSnapshot>,
    val discoveries: Map<String, MutableMap<Pair<Int, Int>, Long>>,
    val visionState: AutomaticVisionState,
    val changedKnowledgePlayers: Set<String> = emptySet(),
    val fogBuildingGhosts: FogBuildingGhostMemory = FogBuildingGhostMemory.EMPTY,
)

internal class BuildingCommit(
    val truth: BuildingTerrain,
    val owners: Map<String, BuildingKnowledge>,
    val discoveries: Map<String, Map<Pair<Int, Int>, Long>>,
    val visibilityMasks: LongArray? = null,
    val maskWordsPerPlayer: Int = 0,
    val changedBuildingPlayers: Set<String> = emptySet(),
)

/** Mutable ownership for one working step; immutable gameplay values are shared until replaced.
 * Add candidate state here, and isolate mutable containers in [fork]. Projection caches that
 * only observePlayer mutates belong to that layer, outside this single-writer transaction.
 */
internal data class StepState(
    var units: MutableMap<String, MutableUnit> = linkedMapOf(),
    var projectiles: MutableList<MutableProjectile> = mutableListOf(),
    var temporaryVision: List<TemporaryVision> = emptyList(),
    var combatFrame: Int = -1,
    var actionClock: Int = 0,
    var nextObjectId: Long = 1L,
    var lastBirthSerial: Long = 0L,
    var buildingWork: BuildingWork = BuildingWork.initial(),
    var productionLedger: ProductionLedger? = null,
    var ordinaryUpgrades: OrdinaryUpgrades? = null,
    var missileTargets: MissileTargetIndex? = null,
    var spatialIndex: WorldSpatialIndex = WorldSpatialIndex(),
    var buildingTerrain: BuildingTerrain? = null,
    var buildingKnowledge: Map<String, BuildingKnowledge> = emptyMap(),
    var pendingBuildingDiscoveries: Map<String, Map<Pair<Int, Int>, Long>> = emptyMap(),
    var stepIndex: Long = 0,
    var simulationTime: Double = 0.0,
    var hasAdvanced: Boolean = false,
    var revision: Long = 0L,
    var pendingEvents: MutableList<Event> = mutableListOf(),
    var pendingCohortMissionEvents: MutableList<CohortMissionEvent> = mutableListOf(),
    var pendingProjectileEvents: MutableList<ProjectileEventObservation> = mutableListOf(),
    var pendingSoundTriggers: MutableList<SoundTriggerObservation> = mutableListOf(),
    var pendingActionResults: MutableList<ActionResult> = mutableListOf(),
    var deferredWindowEvents: MutableList<Event> = mutableListOf(),
    var deferredWindowCohortMissionEvents: MutableList<CohortMissionEvent> = mutableListOf(),
    var deferredWindowProjectileEvents: MutableList<ProjectileEventObservation> = mutableListOf(),
    var deferredWindowActionResults: MutableList<ActionResult> = mutableListOf(),
    var deferredWindowSoundTriggers: MutableList<Pair<Long, SoundTriggerObservation>> = mutableListOf(),
    var latestObservation: Observation? = null,
    var committedObservation: Observation? = null,
    var unmaterializedObservations: MutableList<Observation> = mutableListOf(),
    var scheduledActions: MutableList<Action> = mutableListOf(),
    var movePlanning: MovePlanning = MovePlanning(),
    var flowFields: ChunkedFlowFieldAdapter = ChunkedFlowFieldAdapter(),
    var pendingFlowStart: MutableSet<String> = linkedSetOf(),
    var gateWorkDeferred: Boolean = false,
    var driverPassages: DriverPassageSurvey = DriverPassageSurvey(),
    var passageTracker: MutableMap<String, PassageEntry> = HashMap(),
    var landingOccupancy: LandingOccupancy = LandingOccupancy(),
    var landingsShortOfBudget: Boolean = false,
    var separationInterventions: Long = 0,
    var lp2dCount: Long = 0,
    var lp3dFallbackCount: Long = 0,
    var landingSites: MutableMap<GroupMoveRequest, SharedLandingSites> = mutableMapOf(),
    var factoryStagingGroups: MutableMap<String, GroupMoveRequest> = HashMap(),
    var factoryRallyGroups: MutableMap<String, GroupMoveRequest> = HashMap(),
    var actionResultOwners: IdentityHashMap<ActionResult, String> = IdentityHashMap(),
    var playerActionRevisions: MutableMap<String, Long> = mutableMapOf(),
    var terrainSpace: AuthorizedTerrainSpace = AuthorizedTerrainSpace(),
    var attachedUnitIds: MutableSet<String> = linkedSetOf(),
    var knowledgeStores: Map<String, PlayerTerrainKnowledge>? = null,
    var automaticVisionSnapshots: Map<String, VisionSnapshot>? = null,
    var automaticVisionState: AutomaticVisionState? = null,
    var pathDiagnostics: MutableList<PathSearchSample>? = null,
    var planningWorkDiagnostics: MutableList<PlanningWorkSample>? = null,
    var motionDiagnostics: MutableList<MotionStepSample>? = null,
    var routeContinuationDiagnostics: MutableList<RouteContinuationSample>? = null,
    var pendingKnowledgeDiscoveries: MutableMap<String, MutableMap<Pair<Int, Int>, Long>> = mutableMapOf(),
    var matchRuntime: MatchRuntimeState? = null,
    var scheduledActionGroups: IdentityHashMap<Action, GroupMoveRequest> = IdentityHashMap(),
    var scheduledActionBatchTokens: IdentityHashMap<Action, String> = IdentityHashMap(),
    var queuedTaskGroups: HashMap<String, GroupMoveRequest> = HashMap(),
    var activeBeamsBySource: MutableMap<String, MutableMap<String, MutableProjectile>> = linkedMapOf(),
    var interceptableDirty: Boolean = true,
    var interceptableIndex: InterceptableProjectileIndex? = null,
    var inFlightNuclearCount: Int = 0,
    var forkEpoch: Long = 0L,
    var hasVisibilityMetadataUnits: Boolean = false,
    var blueprintPool: ConstructionBlueprintPool = ConstructionBlueprintPool.EMPTY,
    var destroyedBuildingLog: DestroyedBuildingLog = DestroyedBuildingLog.EMPTY,
    var fogBuildingGhosts: FogBuildingGhostMemory = FogBuildingGhostMemory.EMPTY,
    var lastScheduledBlueprintRevision: Long = -1L,
    var wreckDeathSteps: MutableMap<String, Long> = linkedMapOf(),
    var cohortMissions: CohortMissionRegistry = CohortMissionRegistry(),
) {
    // Non-constructor scratch for bit-exact rollback of in-place TemporaryVision countdowns.
    private var tvRollbackRefs: Array<TemporaryVision?> = emptyArray()
    private var tvRollbackRemaining: FloatArray = FloatArray(0)
    private var tvRollbackCount: Int = 0

    internal fun recordTemporaryVisionRollback(tv: TemporaryVision, prevRemaining: Float) {
        val idx = tvRollbackCount
        if (idx >= tvRollbackRefs.size) {
            val newCap = maxOf(4, tvRollbackRefs.size * 2)
            tvRollbackRefs = tvRollbackRefs.copyOf(newCap)
            tvRollbackRemaining = tvRollbackRemaining.copyOf(newCap)
        }
        tvRollbackRefs[idx] = tv
        tvRollbackRemaining[idx] = prevRemaining
        tvRollbackCount = idx + 1
    }

    internal fun restoreTemporaryVisionRollback() {
        for (i in tvRollbackCount - 1 downTo 0) {
            tvRollbackRefs[i]?.remaining = tvRollbackRemaining[i]
            tvRollbackRefs[i] = null
        }
        tvRollbackCount = 0
    }

    internal fun clearTemporaryVisionRollback() {
        for (i in 0 until tvRollbackCount) {
            tvRollbackRefs[i] = null
        }
        tvRollbackCount = 0
    }

    private fun adoptTemporaryVisionRollbackScratch(source: StepState?) {
        if (source == null || source.tvRollbackRefs.isEmpty()) return
        source.clearTemporaryVisionRollback()
        tvRollbackRefs = source.tvRollbackRefs
        tvRollbackRemaining = source.tvRollbackRemaining
        tvRollbackCount = 0
        source.tvRollbackRefs = emptyArray()
        source.tvRollbackRemaining = FloatArray(0)
    }

    fun fork(
        planningRollback: PathSearchRollback,
        recycleFrom: StepState? = null,
        beamMapPool: ArrayList<MutableMap<String, MutableProjectile>>? = null,
    ): StepState {
        val nextEpoch = forkEpoch + 1L
        val forkedUnits = if (recycleFrom != null) {
            recycleFrom.units.also { it.clear() }
        } else {
            LinkedHashMap<String, MutableUnit>((units.size * 4) / 3 + 2)
        }
        var anyVisMeta = hasVisibilityMetadataUnits
        for ((unitId, unit) in units) {
            if (!anyVisMeta && (unit.reclaimed || unit.nativeTransportPlacement)) anyVisMeta = true
            forkedUnits[unitId] = unit.forkCopy(nextEpoch)
        }
        val forkedProjectiles = if (recycleFrom != null) {
            recycleFrom.projectiles.also { it.clear() }
        } else {
            ArrayList<MutableProjectile>(projectiles.size)
        }
        val forkedBeams = if (recycleFrom != null) {
            recycleFrom.drainActiveBeamMapsInto(beamMapPool)
            recycleFrom.activeBeamsBySource
        } else {
            linkedMapOf<String, MutableMap<String, MutableProjectile>>()
        }
        var forkedInFlightNukes = 0
        for (projectile in projectiles) {
            val isInFlightNuke = projectile.alive && projectile.nuclearTarget != null && ProjectileInterception.isInFlight(projectile)
            val cloned = projectile.copy(
                expansion = projectile.expansion?.let { area -> area.copy(hitUnitIds = LinkedHashSet(area.hitUnitIds)) },
                countedAsInFlightNuke = isInFlightNuke,
            )
            if (isInFlightNuke) forkedInFlightNukes++
            forkedProjectiles.add(cloned)
            if (cloned.beam && cloned.alive) {
                val weaponKey = cloned.sourceWeaponName ?: ""
                val inner = forkedBeams[cloned.sourceUnitId] ?: run {
                    val map = if (beamMapPool != null && beamMapPool.isNotEmpty()) {
                        beamMapPool.removeAt(beamMapPool.size - 1)
                    } else {
                        linkedMapOf()
                    }
                    forkedBeams[cloned.sourceUnitId] = map
                    map
                }
                inner[weaponKey] = cloned
            }
        }
        fun <T> reuseList(target: MutableList<T>?, source: List<T>): MutableList<T> {
            val out = target?.also { it.clear() } ?: ArrayList(source.size)
            if (source.isNotEmpty()) out.addAll(source)
            return out
        }
        fun <K, V> reuseMap(target: MutableMap<K, V>?, source: Map<K, V>, factory: () -> MutableMap<K, V>): MutableMap<K, V> {
            val out = target?.also { it.clear() } ?: factory()
            if (source.isNotEmpty()) out.putAll(source)
            return out
        }
        val forkedScheduledGroups = (recycleFrom?.scheduledActionGroups?.also { it.clear() } ?: IdentityHashMap(scheduledActionGroups.size)).also {
            if (scheduledActionGroups.isNotEmpty()) it.putAll(scheduledActionGroups)
        }
        val forkedScheduledBatchTokens = (recycleFrom?.scheduledActionBatchTokens?.also { it.clear() } ?: IdentityHashMap(scheduledActionBatchTokens.size)).also {
            if (scheduledActionBatchTokens.isNotEmpty()) it.putAll(scheduledActionBatchTokens)
        }
        val forkedQueuedGroups = (recycleFrom?.queuedTaskGroups?.also { it.clear() } ?: HashMap(queuedTaskGroups.size)).also {
            if (queuedTaskGroups.isNotEmpty()) it.putAll(queuedTaskGroups)
        }
        val forkedPendingFlow = (recycleFrom?.pendingFlowStart?.also { it.clear() } ?: LinkedHashSet(pendingFlowStart.size)).also {
            if (pendingFlowStart.isNotEmpty()) it.addAll(pendingFlowStart)
        }
        val forkedLandingSites = (recycleFrom?.landingSites?.also { it.clear() } ?: mutableMapOf()).also {
            for ((req, sites) in landingSites) it[req] = sites.fork(planningRollback)
        }
        val forkedActionResultOwners = (recycleFrom?.actionResultOwners?.also { it.clear() } ?: IdentityHashMap(actionResultOwners.size)).also {
            if (actionResultOwners.isNotEmpty()) it.putAll(actionResultOwners)
        }
        val forkedAttachedUnitIds = (recycleFrom?.attachedUnitIds?.also { it.clear() } ?: LinkedHashSet(attachedUnitIds.size)).also {
            if (attachedUnitIds.isNotEmpty()) it.addAll(attachedUnitIds)
        }
        val forkedUnmaterialized = recycleFrom?.unmaterializedObservations?.also { it.clear() } ?: mutableListOf()
        val forkedDiscoveries = (recycleFrom?.pendingKnowledgeDiscoveries?.also { it.clear() } ?: linkedMapOf()).also {
            for ((pid, cells) in pendingKnowledgeDiscoveries) it[pid] = LinkedHashMap(cells)
        }
        return copy(
            units = forkedUnits,
            spatialIndex = spatialIndex.fork(forkedUnits, recycleFrom = recycleFrom?.spatialIndex),
            projectiles = forkedProjectiles,
            activeBeamsBySource = forkedBeams,
            interceptableDirty = true,
            interceptableIndex = null,
            inFlightNuclearCount = forkedInFlightNukes,
            forkEpoch = nextEpoch,
            hasVisibilityMetadataUnits = anyVisMeta,
            pendingEvents = reuseList(recycleFrom?.pendingEvents, pendingEvents),
            pendingCohortMissionEvents = reuseList(recycleFrom?.pendingCohortMissionEvents, pendingCohortMissionEvents),
            pendingProjectileEvents = reuseList(recycleFrom?.pendingProjectileEvents, pendingProjectileEvents),
            pendingSoundTriggers = reuseList(recycleFrom?.pendingSoundTriggers, pendingSoundTriggers),
            pendingActionResults = reuseList(recycleFrom?.pendingActionResults, pendingActionResults),
            deferredWindowEvents = reuseList(recycleFrom?.deferredWindowEvents, deferredWindowEvents),
            deferredWindowCohortMissionEvents = reuseList(recycleFrom?.deferredWindowCohortMissionEvents, deferredWindowCohortMissionEvents),
            deferredWindowProjectileEvents = reuseList(recycleFrom?.deferredWindowProjectileEvents, deferredWindowProjectileEvents),
            deferredWindowActionResults = reuseList(recycleFrom?.deferredWindowActionResults, deferredWindowActionResults),
            deferredWindowSoundTriggers = reuseList(recycleFrom?.deferredWindowSoundTriggers, deferredWindowSoundTriggers),
            unmaterializedObservations = forkedUnmaterialized,
            scheduledActions = reuseList(recycleFrom?.scheduledActions, scheduledActions),
            scheduledActionGroups = forkedScheduledGroups,
            scheduledActionBatchTokens = forkedScheduledBatchTokens,
            queuedTaskGroups = forkedQueuedGroups,
            movePlanning = movePlanning.fork(planningRollback),
            flowFields = flowFields.fork(planningRollback),
            pendingFlowStart = forkedPendingFlow,
            driverPassages = driverPassages.fork(planningRollback),
            passageTracker = reuseMap(recycleFrom?.passageTracker, passageTracker) { HashMap(passageTracker.size) },
            landingOccupancy = landingOccupancy.fork(planningRollback),
            landingSites = forkedLandingSites,
            factoryStagingGroups = reuseMap(recycleFrom?.factoryStagingGroups, factoryStagingGroups) { HashMap(factoryStagingGroups.size) },
            factoryRallyGroups = reuseMap(recycleFrom?.factoryRallyGroups, factoryRallyGroups) { HashMap(factoryRallyGroups.size) },
            actionResultOwners = forkedActionResultOwners,
            playerActionRevisions = reuseMap(recycleFrom?.playerActionRevisions, playerActionRevisions) { HashMap(playerActionRevisions.size) },
            terrainSpace = terrainSpace.fork(),
            attachedUnitIds = forkedAttachedUnitIds,
            pathDiagnostics = pathDiagnostics?.toMutableList(),
            pendingKnowledgeDiscoveries = forkedDiscoveries,
            matchRuntime = matchRuntime?.fork(),
            wreckDeathSteps = reuseMap(recycleFrom?.wreckDeathSteps, wreckDeathSteps) { LinkedHashMap(wreckDeathSteps.size * 2 + 4) },
            cohortMissions = cohortMissions.fork(),
            // Motion samples are staged separately and appended only on successful publication.
            // Do not recopy the already committed, potentially long diagnostic history per step.
            // Vision source counts and knowledge blocks are immutable; sharing them is a fork.
        ).also { it.adoptTemporaryVisionRollbackScratch(recycleFrom) }
    }

    private fun drainActiveBeamMapsInto(pool: ArrayList<MutableMap<String, MutableProjectile>>?) {
        if (pool != null && activeBeamsBySource.isNotEmpty()) {
            for (inner in activeBeamsBySource.values) {
                inner.clear()
                if (pool.size < MAX_POOLED_BEAM_MAPS) pool.add(inner)
            }
        }
        activeBeamsBySource.clear()
    }

    /**
     * Returns `true` only when no unmaterialized lazy [Observation] still retains a reference to
     * this [StepState]'s `units`/`projectiles` containers (`ENG-P024-003` Top 3).
     */
    fun canSafelyRecycle(): Boolean {
        val comm = committedObservation
        if (comm != null && !comm.isMaterialized && !comm.sampleId.contains(":deferred:")) return false
        val latest = latestObservation
        if (latest != null && !latest.isMaterialized && !latest.sampleId.contains(":deferred:")) return false
        for (i in 0 until unmaterializedObservations.size) {
            if (!unmaterializedObservations[i].isMaterialized) return false
        }
        return true
    }

    /**
     * Releases all retained object references while keeping backing container arrays warm for the
     * next step's [fork] call (`ENG-P024-003` Top 3). Must ONLY be called after a step commits
     * and [canSafelyRecycle] returns `true`.
     */
    fun prepareForRecycle(beamMapPool: ArrayList<MutableMap<String, MutableProjectile>>? = null) {
        units.clear()
        projectiles.clear()
        drainActiveBeamMapsInto(beamMapPool)
        clearTemporaryVisionRollback()
        pendingEvents.clear()
        pendingCohortMissionEvents.clear()
        pendingProjectileEvents.clear()
        pendingSoundTriggers.clear()
        pendingActionResults.clear()
        deferredWindowEvents.clear()
        deferredWindowCohortMissionEvents.clear()
        deferredWindowProjectileEvents.clear()
        deferredWindowActionResults.clear()
        deferredWindowSoundTriggers.clear()
        unmaterializedObservations.clear()
        scheduledActions.clear()
        scheduledActionGroups.clear()
        scheduledActionBatchTokens.clear()
        queuedTaskGroups.clear()
        pendingFlowStart.clear()
        passageTracker.clear()
        landingSites.clear()
        factoryStagingGroups.clear()
        factoryRallyGroups.clear()
        actionResultOwners.clear()
        playerActionRevisions.clear()
        attachedUnitIds.clear()
        pendingKnowledgeDiscoveries.clear()
        latestObservation = null
        committedObservation = null
        knowledgeStores = null
        automaticVisionSnapshots = null
        automaticVisionState = null
        buildingTerrain = null
        buildingKnowledge = emptyMap()
        pendingBuildingDiscoveries = emptyMap()
        missileTargets = null
        matchRuntime = null
        interceptableIndex = null
        pathDiagnostics = null
        planningWorkDiagnostics = null
        cohortMissions = CohortMissionRegistry()
        motionDiagnostics = null
        routeContinuationDiagnostics = null
        blueprintPool = ConstructionBlueprintPool.EMPTY
        destroyedBuildingLog = DestroyedBuildingLog.EMPTY
        fogBuildingGhosts = FogBuildingGhostMemory.EMPTY
        lastScheduledBlueprintRevision = -1L
        wreckDeathSteps.clear()
        spatialIndex.prepareForRecycle()
    }

    fun validate(input: Scenario) = CandidateStepValidation.validate(this, input)

    companion object {
        private const val MAX_POOLED_BEAM_MAPS = 64

        @Volatile
        internal var strictCandidateValidation: Boolean =
            java.lang.Boolean.getBoolean("reforge.validate.strict")

        @Volatile
        internal var strictSpatialIndexValidation: Boolean =
            java.lang.Boolean.getBoolean("reforge.validate.spatialIndex")

        internal fun hasValidProducedUnitId(unitId: String, ownerPlayerId: String): Boolean {
            val prefixLen = 9 + ownerPlayerId.length + 1 // "produced:" + owner + ":"
            if (unitId.length != prefixLen + 32) return false
            if (!unitId.startsWith(SimulationContext.PRODUCED_UNIT_PREFIX)) return false
            if (!unitId.regionMatches(9, ownerPlayerId, 0, ownerPlayerId.length)) return false
            if (unitId[9 + ownerPlayerId.length] != ':') return false
            for (i in prefixLen until prefixLen + 32) {
                val c = unitId[i]
                if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return false
            }
            return true
        }

        internal fun parsePositiveLongAfterPrefix(value: String, prefix: String): Long {
            if (!value.startsWith(prefix) || value.length <= prefix.length) return -1L
            var acc = 0L
            for (i in prefix.length until value.length) {
                val c = value[i]
                if (c < '0' || c > '9') return -1L
                val digit = (c - '0').toLong()
                if (acc > (Long.MAX_VALUE - digit) / 10L) return -1L
                acc = acc * 10L + digit
            }
            return acc
        }

        internal fun isLowerHex32(value: String): Boolean {
            if (value.length != 32) return false
            for (i in 0 until 32) {
                val c = value[i]
                if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return false
            }
            return true
        }
    }
}

/** The former per-field rollback list is now a complete state identity. */
private data class StepCheckpoint(val state: StepState)

/** One entry for all step commit/rollback. Gameplay callbacks preserve their existing order;
 * neither the callback nor future gameplay modules have to coordinate a second rollback list.
 */
internal class CandidateSteps {
    var current: StepState = StepState()
        private set
    private var recycledState: StepState? = null
    private var reusableTranslations: UnitContact.Translations? = null
    private val beamMapPool = ArrayList<MutableMap<String, MutableProjectile>>(8)

    fun reset() {
        current = StepState()
        recycledState = null
        reusableTranslations?.clearForRecycle()
        reusableTranslations = null
        beamMapPool.clear()
    }

    /** Installs a freshly constructed fog-scrubbed [StepState] on an independent search clone. */
    internal fun installState(state: StepState) {
        current = state
        recycledState = null
        reusableTranslations?.clearForRecycle()
        reusableTranslations = null
        beamMapPool.clear()
    }

    fun advance(input: Scenario, step: Step, actions: List<Action>,
                observe: (Long, Double, Long) -> Observation,
                update: (CandidateStep) -> Unit): Observation =
        advance(input, step, actions, observe, materializeObservation = true, update = update)

    fun advance(input: Scenario, step: Step, actions: List<Action>,
                observe: (Long, Double, Long) -> Observation,
                materializeObservation: Boolean,
                worldId: String = current.committedObservation?.worldId ?: input.scenarioId,
                profiler: SimHotspotCollector? = null,
                update: (CandidateStep) -> Unit): Observation {
        val previous = StepCheckpoint(current)
        val planningRollback = PathSearchRollback()
        val recycle = recycledState
        recycledState = null
        val forkStart = if (profiler != null) System.nanoTime() else 0L
        val forkedState = previous.state.fork(planningRollback, recycleFrom = recycle, beamMapPool = beamMapPool)
        if (profiler != null) profiler.addNanos(SimHotspotStage.SIM_FORK_COMMIT, System.nanoTime() - forkStart)
        val pooledTranslations = reusableTranslations
        reusableTranslations = null
        val candidate = CandidateStep(forkedState, step, pooledTranslations)
        current = candidate.state
        try {
            update(candidate)
            val observation = candidate.publish(input, actions, observe, materializeObservation, worldId, profiler)
            val commitStart = if (profiler != null) System.nanoTime() else 0L
            candidate.state.clearTemporaryVisionRollback()
            candidate.releasePreviousKnowledge(previous.state)
            planningRollback.commit()
            if (previous.state.canSafelyRecycle()) {
                previous.state.prepareForRecycle(beamMapPool)
                recycledState = previous.state
            }
            candidate.translations.clearForRecycle()
            reusableTranslations = candidate.translations
            if (profiler != null) {
                profiler.addNanos(SimHotspotStage.SIM_FORK_COMMIT, System.nanoTime() - commitStart)
                profiler.recordStepCompleted()
            }
            return observation
        } catch (failure: Exception) {
            current = previous.state
            recycledState = null
            candidate.translations.clearForRecycle()
            reusableTranslations = candidate.translations
            planningRollback.restore()
            candidate.abort()
            throw failure
        }
    }
}

/** Owns projected resources and the publication window, as well as the working state. */
internal class CandidateStep(
    val state: StepState,
    private val step: Step,
    recycledTranslations: UnitContact.Translations? = null,
) {
    val translations = if (recycledTranslations != null) {
        recycledTranslations.reset(
            delta = step.delta,
            spatialIndex = state.spatialIndex,
            isSeparatingBirth = FactoryExit::isFactoryDeparture,
            containsAdjustedSlots = { moved, map, pos -> UnitAttachments.containsAdjustedSlots(state.units, moved, map, pos) },
            movePending = { id ->
                (state.movePlanning.pending(id) && !state.movePlanning.repairing(id)) || id in state.pendingFlowStart
            },
        )
        recycledTranslations
    } else {
        UnitContact.Translations(
            delta = step.delta,
            spatialIndex = state.spatialIndex,
            isSeparatingBirth = FactoryExit::isFactoryDeparture,
            containsAdjustedSlots = { moved, map, pos -> UnitAttachments.containsAdjustedSlots(state.units, moved, map, pos) },
        ) { id ->
            (state.movePlanning.pending(id) && !state.movePlanning.repairing(id)) || id in state.pendingFlowStart
        }
    }
    val stepStartNextObjectId: Long = state.nextObjectId
    val motionSamples = state.motionDiagnostics?.let { mutableListOf<MotionStepSample>() }
    val routeContinuationSamples = state.routeContinuationDiagnostics?.let { mutableListOf<RouteContinuationSample>() }
    var planningWorkSample: PlanningWorkSample? = null
    private var knowledge: AutomaticKnowledgeCommit? = null
    private var buildings: BuildingCommit? = null
    val vision: Map<String, VisionSnapshot>? get() = knowledge?.views ?: state.automaticVisionSnapshots

    fun stageKnowledge(next: AutomaticKnowledgeCommit?) { knowledge = next }
    fun stageBuildings(next: BuildingCommit?) { buildings = next }

    fun publish(input: Scenario, actions: List<Action>, observe: (Long, Double, Long) -> Observation,
                materializeObservation: Boolean = true,
                worldId: String = state.committedObservation?.worldId ?: input.scenarioId,
                profiler: SimHotspotCollector? = null): Observation {
        val nextTime = state.simulationTime + step.delta
        require(nextTime.isFinite()) { "Simulation time must remain finite" }
        val contactStart = if (profiler != null) System.nanoTime() else 0L
        translations.finish(state.units.values, motionSamples, state.landingOccupancy)
        val publishStart = if (profiler != null) {
            val now = System.nanoTime()
            profiler.addNanos(SimHotspotStage.SIM_CONTACT, now - contactStart)
            now
        } else 0L
        state.validate(input)
        val nextRevision = state.revision + 1L
        val committedMotion = motionSamples?.let { checkNotNull(state.motionDiagnostics) }
        val observation: Observation
        val owners: IdentityHashMap<ActionResult, String>
        if (materializeObservation) {
            if (state.deferredWindowEvents.isNotEmpty()) {
                state.pendingEvents.addAll(0, state.deferredWindowEvents)
                state.deferredWindowEvents.clear()
            }
            if (state.deferredWindowCohortMissionEvents.isNotEmpty()) {
                state.pendingCohortMissionEvents.addAll(0, state.deferredWindowCohortMissionEvents)
                state.deferredWindowCohortMissionEvents.clear()
            }
            if (state.deferredWindowProjectileEvents.isNotEmpty()) {
                state.pendingProjectileEvents.addAll(0, state.deferredWindowProjectileEvents)
                state.deferredWindowProjectileEvents.clear()
            }
            if (state.deferredWindowActionResults.isNotEmpty()) {
                state.pendingActionResults.addAll(0, state.deferredWindowActionResults)
                state.deferredWindowActionResults.clear()
            }
            observation = observe(step.stepIndex, nextTime, nextRevision)
            owners = IdentityHashMap(observation.actionResults.size)
            for (result in observation.actionResults) state.actionResultOwners[result]?.let { owners[result] = it }
        } else {
            if (state.pendingEvents.isNotEmpty()) state.deferredWindowEvents.addAll(state.pendingEvents)
            if (state.pendingCohortMissionEvents.isNotEmpty()) {
                state.deferredWindowCohortMissionEvents.addAll(state.pendingCohortMissionEvents)
            }
            if (state.pendingProjectileEvents.isNotEmpty()) state.deferredWindowProjectileEvents.addAll(state.pendingProjectileEvents)
            state.deferredWindowActionResults.clear()
            if (state.pendingActionResults.isNotEmpty()) state.deferredWindowActionResults.addAll(state.pendingActionResults)
            if (state.pendingSoundTriggers.isNotEmpty()) {
                for (trigger in state.pendingSoundTriggers) {
                    state.deferredWindowSoundTriggers += step.stepIndex to trigger
                }
            }
            owners = IdentityHashMap(state.deferredWindowActionResults.size)
            for (result in state.deferredWindowActionResults) state.actionResultOwners[result]?.let { owners[result] = it }
            val timed = if (state.deferredWindowSoundTriggers.isEmpty()) null else immutable(state.deferredWindowSoundTriggers)
            val allTriggers = timed?.map { it.second } ?: emptyList()
            observation = Observation(
                sampleId = "${input.scenarioId}:deferred:step${step.stepIndex}:$nextRevision",
                worldId = worldId,
                scenarioId = input.scenarioId,
                stepIndex = step.stepIndex,
                simulationTime = nextTime,
                events = emptyList(),
                actionResults = emptyList(),
                projectileEvents = emptyList(),
                soundTriggers = allTriggers,
                timedSoundTriggers = timed,
                matchOutcome = state.matchRuntime?.observe(),
            ) {
                LazyObservationPayload(
                    units = emptyList(),
                    projectiles = emptyList(),
                    combat = null,
                    economy = null,
                    production = null,
                    upgrades = null,
                    construction = null,
                    incomeStates = emptyList(),
                    reclaimedUnitIds = null,
                )
            }
        }

        state.pendingKnowledgeDiscoveries.clear()
        knowledge?.let {
            state.knowledgeStores = it.stores
            state.automaticVisionSnapshots = it.views
            state.automaticVisionState = it.visionState
            state.fogBuildingGhosts = it.fogBuildingGhosts
            state.pendingKnowledgeDiscoveries.putAll(it.discoveries)
        }
        buildings?.let {
            state.buildingTerrain = it.truth
            state.buildingKnowledge = it.owners
            state.pendingBuildingDiscoveries = it.discoveries
        }
        if (actions.isNotEmpty()) {
            state.scheduledActions.removeAll(actions.toSet())
            for (act in actions) {
                state.scheduledActionGroups.remove(act)
                state.scheduledActionBatchTokens.remove(act)
            }
        }
        if (state.queuedTaskGroups.isNotEmpty()) {
            val liveTaskIds = HashSet<String>(state.queuedTaskGroups.size * 2)
            for (u in state.units.values) {
                if (!u.alive) continue
                for (t in u.tasks) liveTaskIds.add(t.actionId)
            }
            state.queuedTaskGroups.keys.retainAll(liveTaskIds)
        }
        state.stepIndex = step.stepIndex
        state.hasAdvanced = true
        state.simulationTime = nextTime
        state.revision = nextRevision
        state.latestObservation = if (materializeObservation) observation else null
        state.committedObservation = observation
        // Retain only the committed result window and subsequent immediate results.
        state.actionResultOwners = owners
        state.pendingEvents.clear()
        state.pendingCohortMissionEvents.clear()
        state.pendingProjectileEvents.clear()
        state.pendingSoundTriggers.clear()
        state.pendingActionResults.clear()
        motionSamples?.let { checkNotNull(committedMotion).addAll(it) }
        routeContinuationSamples?.let { checkNotNull(state.routeContinuationDiagnostics).addAll(it) }
        planningWorkSample?.let { checkNotNull(state.planningWorkDiagnostics).add(it) }
        if (profiler != null) profiler.addNanos(SimHotspotStage.SIM_FORK_COMMIT, System.nanoTime() - publishStart)
        return observation
    }

    fun releasePreviousKnowledge(previous: StepState) {
        if (knowledge != null) previous.knowledgeStores?.values?.forEach { it.close() }
    }

    fun abort() {
        state.restoreTemporaryVisionRollback()
        knowledge?.stores?.values?.forEach { it.close() }
    }
}

package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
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
import com.rustedwarfare.reforge.core.sim.script.committedSight

internal data class AutomaticKnowledgeCommit(
    val stores: Map<String, PlayerTerrainKnowledge>,
    val views: Map<String, VisionSnapshot>,
    val discoveries: Map<String, MutableMap<Pair<Int, Int>, Long>>,
    val visionState: AutomaticVisionState,
    val changedKnowledgePlayers: Set<String> = emptySet(),
    val fogBuildingGhosts: FogBuildingGhostMemory = FogBuildingGhostMemory.EMPTY,
    val sightMap: MapDefinition? = null,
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
    var slots: UnitSlots = UnitSlots(),
    var modBus: ModEventActionBus? = null,
    var customResources: Map<String, com.rustedwarfare.reforge.core.content.CustomResourceDefinition> = emptyMap(),
    val customBalances: MutableMap<String, MutableMap<String, Double>> = sortedMapOf(),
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
    var firstCommittedStep: Long = -1L,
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
    var pendingFlowStart: OrderedIds = OrderedIds(),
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
    var matchTimeline: PostMatchTimelineTracker? = null,
    var scheduledActionGroups: IdentityHashMap<Action, GroupMoveRequest> = IdentityHashMap(),
    var scheduledActionBatchTokens: IdentityHashMap<Action, String> = IdentityHashMap(),
    var queuedTaskGroups: OrderedIdTable<GroupMoveRequest> = OrderedIdTable(),
    var activeBeamsBySource: OrderedIdTable<OrderedIdTable<MutableProjectile>> = OrderedIdTable(),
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
    var activeSubWorldId: String = Scenario.DEFAULT_SUB_WORLD_ID,
    var displays: List<DisplayBinding> = emptyList(),
    var buttons: Map<String, ButtonBinding> = emptyMap(),
    var buttonClicks: List<ScriptButtonAction> = emptyList(),
    var stageAccess: Map<String, StageAccess> = emptyMap(),
    var subWorlds: LinkedHashMap<String, SubWorldSlot>? = null,
    var playableZoneMask: com.rustedwarfare.reforge.core.content.PlayableZoneMask? = null,
    var pendingZoneMutations: MutableList<PendingZoneMutation> = mutableListOf(),
    var pendingTransfers: MutableList<PendingUnitTransfer> = mutableListOf(),
    var transferHysteresisLocks: MutableMap<String, MutableMap<String, HysteresisLock>> = linkedMapOf(),
    var regionTransferLinks: MutableList<RegionTransferLink> = mutableListOf(),
    var scheduledActionWorlds: IdentityHashMap<Action, String> = IdentityHashMap(),
    var totalCompletedTransfers: Long = 0L,
    var totalHysteresisSkips: Long = 0L,
    var scriptSidecar: com.rustedwarfare.reforge.core.sim.primitives.UnitScriptSidecar =
        com.rustedwarfare.reforge.core.sim.primitives.UnitScriptSidecar.EMPTY,
    var removeProtectionRules: com.rustedwarfare.reforge.core.sim.primitives.RemoveProtectionRules =
        com.rustedwarfare.reforge.core.sim.primitives.RemoveProtectionRules.EMPTY,
    var dynamicRules: com.rustedwarfare.reforge.core.sim.primitives.DynamicMatchRulesState =
        com.rustedwarfare.reforge.core.sim.primitives.DynamicMatchRulesState.EMPTY,
    var tileDeltaTable: com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable =
        com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable.EMPTY,
    var pendingTileMutations: MutableList<com.rustedwarfare.reforge.core.sim.primitives.PendingTileSetMutation> = mutableListOf(),
    var recentAuthoritativeMessages: MutableList<com.rustedwarfare.reforge.core.sim.primitives.ScopedAuthoritativeMessage> = mutableListOf(),
    var pendingCameraCues: MutableList<Pair<Long, OfflineCameraCue>> = mutableListOf(),
    var nextCameraCueSeq: Long = 1L,
    var nextOrderActionSeq: Long = 1L,
    var scriptSpawnSequence: Long = 0L,
) {
    val publication = PublicationWindow(this)

    fun ensureMutableDynamicRules(): com.rustedwarfare.reforge.core.sim.primitives.DynamicMatchRulesState {
        if (dynamicRules === com.rustedwarfare.reforge.core.sim.primitives.DynamicMatchRulesState.EMPTY) {
            dynamicRules = com.rustedwarfare.reforge.core.sim.primitives.DynamicMatchRulesState()
        }
        return dynamicRules
    }

    fun ensureMutableTileDeltaTable(): com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable {
        if (tileDeltaTable === com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable.EMPTY) {
            tileDeltaTable = com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable()
        }
        return tileDeltaTable
    }

    fun appendAuthoritativeMessage(msg: com.rustedwarfare.reforge.core.sim.primitives.ScopedAuthoritativeMessage) {
        if (recentAuthoritativeMessages.size >= 32) {
            recentAuthoritativeMessages.removeAt(0)
        }
        recentAuthoritativeMessages.add(msg)
    }

    fun appendRuntimeCameraCue(cue: OfflineCameraCue) {
        if (pendingCameraCues.size >= 32) {
            pendingCameraCues.removeAt(0)
        }
        pendingCameraCues.add(nextCameraCueSeq++ to cue)
    }

    fun ensureMutableScriptSidecar(): com.rustedwarfare.reforge.core.sim.primitives.UnitScriptSidecar {
        if (scriptSidecar === com.rustedwarfare.reforge.core.sim.primitives.UnitScriptSidecar.EMPTY) {
            scriptSidecar = com.rustedwarfare.reforge.core.sim.primitives.UnitScriptSidecar()
        }
        return scriptSidecar
    }

    fun ensureMutableRemoveProtectionRules(): com.rustedwarfare.reforge.core.sim.primitives.RemoveProtectionRules {
        if (removeProtectionRules === com.rustedwarfare.reforge.core.sim.primitives.RemoveProtectionRules.EMPTY) {
            removeProtectionRules = com.rustedwarfare.reforge.core.sim.primitives.RemoveProtectionRules()
        }
        return removeProtectionRules
    }

    fun rebuildSlots(players: List<Player>) {
        val retained = slots.attached()
        for (overlay in retained.values) overlay.invalidateStale(slots)
        slots.rebuild(units.values, players)
        for ((id, overlay) in retained) {
            val unit = units[id] ?: continue
            if (unit.slotIndex >= 0) {
                overlay.remap(slots, units)
                slots.install(unit, overlay)
            }
        }
        for (i in 0 until activeBeamsBySource.size) {
            slots.setBeams(units[activeBeamsBySource.id(i)], activeBeamsBySource.item(i))
        }
    }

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

    private val pool = StepCopyPool()

    fun fork(
        planningRollback: PathSearchRollback,
        recycleFrom: StepState? = null,
    ): StepState {
        val nextEpoch = forkEpoch + 1L
        val dst = recycleFrom ?: StepState()
        require(dst !== this && dst.canSafelyRecycle())
        dst.modBus = modBus?.fork()
        dst.customResources = customResources
        dst.customBalances.clear()
        if (customBalances.isNotEmpty()) for ((player, balances) in customBalances) dst.customBalances[player] = balances.toSortedMap()
        dst.stageAccess = stageAccess
        dst.displays = displays
        dst.buttons = buttons
        dst.buttonClicks = emptyList()
        val mySubWorlds = subWorlds
        if (mySubWorlds != null) {
            SubWorldStateMount.syncMounted(this)
            val dstSubWorlds = dst.subWorlds ?: LinkedHashMap<String, SubWorldSlot>(mySubWorlds.size * 2)
            val oldDstSubWorlds = if (dst.subWorlds != null) LinkedHashMap(dstSubWorlds) else null
            dstSubWorlds.clear()
            for ((wid, slot) in mySubWorlds) {
                dstSubWorlds[wid] = slot.fork(planningRollback, recycleFrom = oldDstSubWorlds?.get(wid))
            }
            dst.subWorlds = dstSubWorlds
            dst.activeSubWorldId = activeSubWorldId
            dst.scheduledActionGroups.syncLookup(scheduledActionGroups)
            dst.scheduledActionBatchTokens.syncLookup(scheduledActionBatchTokens)
            dst.scheduledActionWorlds.syncLookup(scheduledActionWorlds)
            dst.actionResultOwners.syncLookup(actionResultOwners)
            dst.unmaterializedObservations.clear()
            dst.combatFrame = combatFrame
            dst.actionClock = actionClock
            dst.nextObjectId = nextObjectId
            dst.lastBirthSerial = lastBirthSerial
            dst.buildingWork = buildingWork
            dst.productionLedger = productionLedger
            dst.ordinaryUpgrades = ordinaryUpgrades
            dst.stepIndex = stepIndex
            dst.firstCommittedStep = firstCommittedStep
            dst.simulationTime = simulationTime
            dst.hasAdvanced = hasAdvanced
            dst.revision = revision
            dst.pendingEvents.overwriteFrom(pendingEvents)
            dst.pendingCohortMissionEvents.overwriteFrom(pendingCohortMissionEvents)
            dst.pendingProjectileEvents.overwriteFrom(pendingProjectileEvents)
            dst.pendingSoundTriggers.overwriteFrom(pendingSoundTriggers)
            dst.pendingActionResults.overwriteFrom(pendingActionResults)
            dst.deferredWindowEvents.overwriteFrom(deferredWindowEvents)
            dst.deferredWindowCohortMissionEvents.overwriteFrom(deferredWindowCohortMissionEvents)
            dst.deferredWindowProjectileEvents.overwriteFrom(deferredWindowProjectileEvents)
            dst.deferredWindowActionResults.overwriteFrom(deferredWindowActionResults)
            dst.deferredWindowSoundTriggers.overwriteFrom(deferredWindowSoundTriggers)
            dst.latestObservation = latestObservation
            dst.committedObservation = committedObservation
            dst.scheduledActions.overwriteFrom(scheduledActions)
            dst.separationInterventions = separationInterventions
            dst.lp2dCount = lp2dCount
            dst.lp3dFallbackCount = lp3dFallbackCount
            dst.playerActionRevisions.syncOrdered(playerActionRevisions)
            dst.pathDiagnostics = pathDiagnostics?.let { samples ->
                (dst.pathDiagnostics ?: ArrayList()).also { it.overwriteFrom(samples) }
            }
            dst.planningWorkDiagnostics = planningWorkDiagnostics
            dst.motionDiagnostics = motionDiagnostics
            dst.routeContinuationDiagnostics = routeContinuationDiagnostics
            dst.matchRuntime = matchRuntime?.fork(dst.matchRuntime)
            dst.matchTimeline = matchTimeline?.fork(dst.matchTimeline)
            dst.forkEpoch = nextEpoch
            dst.pendingZoneMutations.overwriteFrom(pendingZoneMutations)
            dst.pendingTransfers.overwriteFrom(pendingTransfers)
            SubWorldStateMount.forkHysteresisLocks(transferHysteresisLocks, dst.transferHysteresisLocks)
            SubWorldStateMount.forkRegionLinks(regionTransferLinks, dst.regionTransferLinks)
            dst.totalCompletedTransfers = totalCompletedTransfers
            dst.totalHysteresisSkips = totalHysteresisSkips
            dst.scriptSidecar = scriptSidecar.fork()
            dst.removeProtectionRules = removeProtectionRules.fork()
            dst.dynamicRules = dynamicRules.fork()
            dst.pendingTileMutations.overwriteFrom(pendingTileMutations)
            dst.recentAuthoritativeMessages.overwriteFrom(recentAuthoritativeMessages)
            dst.pendingCameraCues.overwriteFrom(pendingCameraCues)
            dst.nextCameraCueSeq = nextCameraCueSeq
            dst.nextOrderActionSeq = nextOrderActionSeq
            dst.scriptSpawnSequence = scriptSpawnSequence
            dst.publication.inherit(publication)
            val mounted = dstSubWorlds[dst.activeSubWorldId] ?: dstSubWorlds.values.first()
            SubWorldStateMount.mountInto(dst, mounted)
            return dst
        }
        dst.subWorlds = null
        dst.activeSubWorldId = activeSubWorldId
        val forkedUnits = dst.units
        // Retain the common prefix, including its map nodes. A deletion or reorder
        // invalidates only the suffix, never the source traversal order.
        val previousUnits = forkedUnits.entries.iterator()
        var previousCount = forkedUnits.size
        val forkedSlots = slots.forkInto(dst.slots)
        dst.pool.begin()
        var anyVisMeta = hasVisibilityMetadataUnits
        for ((unitId, unit) in units) {
            if (!anyVisMeta && (unit.reclaimed || unit.nativeTransportPlacement)) anyVisMeta = true
            val work = dst.pool.unit(unit, nextEpoch)
            if (previousCount > 0) {
                previousCount--
                val row = previousUnits.next()
                if (row.key == unitId) {
                    if (row.value !== work) row.setValue(work)
                } else {
                    previousUnits.remove()
                    while (previousCount > 0) {
                        previousCount--
                        previousUnits.next()
                        previousUnits.remove()
                    }
                    forkedUnits[unitId] = work
                }
            } else forkedUnits[unitId] = work
            forkedSlots.attachCopy(work)
        }
        while (previousCount > 0) {
            previousCount--
            previousUnits.next()
            previousUnits.remove()
        }
        val forkedProjectiles = dst.projectiles
        forkedProjectiles.clear()
        dst.recycleBeamMaps()
        val forkedBeams = dst.activeBeamsBySource
        var forkedInFlightNukes = 0
        forkedSlots.beginExpansions()
        for (i in projectiles.indices) {
            val projectile = projectiles[i]
            val isInFlightNuke = projectile.alive && projectile.nuclearTarget != null && ProjectileInterception.isInFlight(projectile)
            val cloned = dst.pool.projectile(i, projectile, forkedSlots, isInFlightNuke)
            if (isInFlightNuke) forkedInFlightNukes++
            forkedProjectiles.add(cloned)
            if (cloned.beam && cloned.alive) {
                val weaponKey = cloned.sourceWeaponName ?: ""
                val inner = forkedBeams[cloned.sourceUnitId] ?: run {
                    val map = forkedSlots.borrowBeamTable()
                    forkedSlots.setBeams(forkedUnits[cloned.sourceUnitId], map)
                    forkedBeams[cloned.sourceUnitId] = map
                    map
                }
                inner[weaponKey] = cloned
            }
        }
        dst.scheduledActionGroups.syncLookup(scheduledActionGroups)
        dst.scheduledActionBatchTokens.syncLookup(scheduledActionBatchTokens)
        dst.queuedTaskGroups.copyFrom(queuedTaskGroups)
        dst.pendingFlowStart.copyFrom(pendingFlowStart)
        if (!dst.landingSites.keys.sameOrder(landingSites.keys)) dst.landingSites.clear()
        for ((req, sites) in landingSites) dst.landingSites[req] = sites.fork(planningRollback)
        dst.actionResultOwners.syncLookup(actionResultOwners)
        dst.attachedUnitIds.syncOrdered(attachedUnitIds)
        dst.unmaterializedObservations.clear()
        dst.pendingKnowledgeDiscoveries.clear()
        for ((pid, cells) in pendingKnowledgeDiscoveries) {
            dst.pendingKnowledgeDiscoveries[pid] = dst.pool.discovery(dst.pendingKnowledgeDiscoveries.size, cells)
        }

        // Diagnostic histories other than path samples append only on successful publication.
        // Immutable values (including vision blocks) retain their original sharing semantics.
        dst.temporaryVision = temporaryVision
        dst.combatFrame = combatFrame
        dst.actionClock = actionClock
        dst.nextObjectId = nextObjectId
        dst.lastBirthSerial = lastBirthSerial
        dst.buildingWork = buildingWork
        dst.productionLedger = productionLedger
        dst.ordinaryUpgrades = ordinaryUpgrades
        dst.missileTargets = missileTargets
        dst.spatialIndex = spatialIndex.fork(forkedUnits, recycleFrom = recycleFrom?.spatialIndex)
        dst.buildingTerrain = buildingTerrain
        dst.buildingKnowledge = buildingKnowledge
        dst.pendingBuildingDiscoveries = pendingBuildingDiscoveries
        dst.stepIndex = stepIndex
        dst.firstCommittedStep = firstCommittedStep
        dst.simulationTime = simulationTime
        dst.hasAdvanced = hasAdvanced
        dst.revision = revision
        dst.pendingEvents.overwriteFrom(pendingEvents)
        dst.pendingCohortMissionEvents.overwriteFrom(pendingCohortMissionEvents)
        dst.pendingProjectileEvents.overwriteFrom(pendingProjectileEvents)
        dst.pendingSoundTriggers.overwriteFrom(pendingSoundTriggers)
        dst.pendingActionResults.overwriteFrom(pendingActionResults)
        dst.deferredWindowEvents.overwriteFrom(deferredWindowEvents)
        dst.deferredWindowCohortMissionEvents.overwriteFrom(deferredWindowCohortMissionEvents)
        dst.deferredWindowProjectileEvents.overwriteFrom(deferredWindowProjectileEvents)
        dst.deferredWindowActionResults.overwriteFrom(deferredWindowActionResults)
        dst.deferredWindowSoundTriggers.overwriteFrom(deferredWindowSoundTriggers)
        dst.latestObservation = latestObservation
        dst.committedObservation = committedObservation
        dst.scheduledActions.overwriteFrom(scheduledActions)
        dst.movePlanning = movePlanning.fork(planningRollback)
        dst.flowFields = flowFields.fork(planningRollback)
        dst.gateWorkDeferred = gateWorkDeferred
        dst.driverPassages = driverPassages.fork(planningRollback)
        dst.passageTracker.syncLookup(passageTracker)
        dst.landingOccupancy = landingOccupancy.fork(planningRollback)
        dst.landingsShortOfBudget = landingsShortOfBudget
        dst.separationInterventions = separationInterventions
        dst.lp2dCount = lp2dCount
        dst.lp3dFallbackCount = lp3dFallbackCount
        dst.factoryStagingGroups.syncLookup(factoryStagingGroups)
        dst.factoryRallyGroups.syncLookup(factoryRallyGroups)
        dst.playerActionRevisions.syncOrdered(playerActionRevisions)
        dst.terrainSpace = terrainSpace.fork(dst.terrainSpace)
        dst.knowledgeStores = knowledgeStores
        dst.automaticVisionSnapshots = automaticVisionSnapshots
        dst.automaticVisionState = automaticVisionState
        dst.pathDiagnostics = pathDiagnostics?.let { samples ->
            (dst.pathDiagnostics ?: ArrayList()).also { it.overwriteFrom(samples) }
        }
        dst.planningWorkDiagnostics = planningWorkDiagnostics
        dst.motionDiagnostics = motionDiagnostics
        dst.routeContinuationDiagnostics = routeContinuationDiagnostics
        dst.matchRuntime = matchRuntime?.fork(dst.matchRuntime)
        dst.matchTimeline = matchTimeline?.fork(dst.matchTimeline)
        dst.interceptableDirty = true
        dst.interceptableIndex = null
        dst.inFlightNuclearCount = forkedInFlightNukes
        dst.forkEpoch = nextEpoch
        dst.hasVisibilityMetadataUnits = anyVisMeta
        dst.blueprintPool = blueprintPool
        dst.destroyedBuildingLog = destroyedBuildingLog
        dst.fogBuildingGhosts = fogBuildingGhosts
        dst.lastScheduledBlueprintRevision = lastScheduledBlueprintRevision
        dst.wreckDeathSteps.syncOrdered(wreckDeathSteps)
        dst.cohortMissions = cohortMissions.fork(dst.cohortMissions)
        dst.playableZoneMask = playableZoneMask
        dst.pendingZoneMutations.overwriteFrom(pendingZoneMutations)
        dst.pendingTransfers.overwriteFrom(pendingTransfers)
        SubWorldStateMount.forkHysteresisLocks(transferHysteresisLocks, dst.transferHysteresisLocks)
        SubWorldStateMount.forkRegionLinks(regionTransferLinks, dst.regionTransferLinks)
        dst.scheduledActionWorlds.syncLookup(scheduledActionWorlds)
        dst.totalCompletedTransfers = totalCompletedTransfers
        dst.totalHysteresisSkips = totalHysteresisSkips
        dst.scriptSidecar = scriptSidecar.fork()
        dst.removeProtectionRules = removeProtectionRules.fork()
        dst.dynamicRules = dynamicRules.fork()
        dst.tileDeltaTable = tileDeltaTable.fork()
        dst.pendingTileMutations.overwriteFrom(pendingTileMutations)
        dst.recentAuthoritativeMessages.overwriteFrom(recentAuthoritativeMessages)
        dst.pendingCameraCues.overwriteFrom(pendingCameraCues)
        dst.nextCameraCueSeq = nextCameraCueSeq
        dst.nextOrderActionSeq = nextOrderActionSeq
        dst.scriptSpawnSequence = scriptSpawnSequence
        dst.publication.inherit(publication)
        return dst
    }

    private fun recycleBeamMaps() {
        for (i in 0 until activeBeamsBySource.size) {
            slots.recycleBeamTable(activeBeamsBySource.item(i))
        }
        activeBeamsBySource.clear()
    }

    /**
     * Returns `true` only when no unmaterialized lazy [Observation] still retains a reference to
     * this [StepState]'s `units`/`projectiles` containers (`ENG-P024-003` Top 3).
     */
    fun canSafelyRecycle(): Boolean = publication.canRecycle()

    /**
     * Drops frame references and keeps lane-owned entity shells and registries for the
     * next step's [fork] call (`ENG-P024-003` Top 3). Must ONLY be called after a step commits
     * and [canSafelyRecycle] returns `true`.
     */
    fun prepareForRecycle() {
        // The outer multi-world state aliases the mounted slot, which can still be shared.
        // Each slot recycles its own local containers exactly once below.
        if (subWorlds == null) {
            projectiles.clear()
            recycleBeamMaps()
            queuedTaskGroups.clear()
            pendingFlowStart.clear()
            attachedUnitIds.clear()
            pendingKnowledgeDiscoveries.clear()
        }
        clearTemporaryVisionRollback()
        pendingEvents.clear()
        pendingCohortMissionEvents.clear()
        pendingProjectileEvents.clear()
        pendingSoundTriggers.clear()
        pendingActionResults.clear()
        publication.release()
        scheduledActions.clear()
        scheduledActionGroups.clear()
        scheduledActionBatchTokens.clear()
        pendingZoneMutations.clear()
        actionResultOwners.clear()
        knowledgeStores = null
        automaticVisionSnapshots = null
        automaticVisionState = null
        buildingTerrain = null
        buildingKnowledge = emptyMap()
        pendingBuildingDiscoveries = emptyMap()
        missileTargets = null
        interceptableIndex = null
        planningWorkDiagnostics = null
        motionDiagnostics = null
        routeContinuationDiagnostics = null
        blueprintPool = ConstructionBlueprintPool.EMPTY
        destroyedBuildingLog = DestroyedBuildingLog.EMPTY
        fogBuildingGhosts = FogBuildingGhostMemory.EMPTY
        lastScheduledBlueprintRevision = -1L
        pendingTransfers.clear()
        transferHysteresisLocks.clear()
        regionTransferLinks.clear()
        scheduledActionWorlds.clear()
        scriptSidecar = com.rustedwarfare.reforge.core.sim.primitives.UnitScriptSidecar.EMPTY
        removeProtectionRules = com.rustedwarfare.reforge.core.sim.primitives.RemoveProtectionRules.EMPTY
        dynamicRules = com.rustedwarfare.reforge.core.sim.primitives.DynamicMatchRulesState.EMPTY
        tileDeltaTable = com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable.EMPTY
        pendingTileMutations.clear()
        recentAuthoritativeMessages.clear()
        pendingCameraCues.clear()
        nextCameraCueSeq = 1L
        nextOrderActionSeq = 1L
        scriptSpawnSequence = 0L
        firstCommittedStep = -1L
        subWorlds?.values?.forEach { it.prepareForRecycle() }
        if (subWorlds == null) {
            spatialIndex.prepareForRecycle()
        }
    }

    fun validate(input: Scenario) {
        if (modBus == null) CandidateStepValidation.validate(this, input)
        else validateInstanceLimits(input)
    }

    companion object {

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

    fun reset() {
        current.flowFields.clear()
        current.subWorlds?.values?.forEach { it.state.flowFields.clear() }
        current = StepState()
        recycledState = null
        reusableTranslations?.clearForRecycle()
        reusableTranslations = null
    }

    /** Installs a freshly constructed fog-scrubbed [StepState] on an independent search clone. */
    internal fun installState(state: StepState) {
        current = state
        recycledState = null
        reusableTranslations?.clearForRecycle()
        reusableTranslations = null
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
        val forkedState = previous.state.fork(planningRollback, recycleFrom = recycle)
        if (!forkedState.hasAdvanced) {
            forkedState.firstCommittedStep = step.stepIndex
        }
        if (profiler != null) profiler.addNanos(SimHotspotStage.SIM_FORK_COMMIT, System.nanoTime() - forkStart)
        val pooledTranslations = reusableTranslations
        reusableTranslations = null
        val candidate = CandidateStep(forkedState, step, pooledTranslations, planningRollback)
        current = candidate.state
        try {
            update(candidate)
            val observation = candidate.publish(input, actions, observe, materializeObservation, worldId, profiler)
            val commitStart = if (profiler != null) System.nanoTime() else 0L
            candidate.state.clearTemporaryVisionRollback()
            candidate.releasePreviousKnowledge(previous.state)
            planningRollback.commit()
            if (previous.state.canSafelyRecycle()) {
                previous.state.prepareForRecycle()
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
    val planningRollback: PathSearchRollback = PathSearchRollback(),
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
    private var multiWorldKnowledge: LinkedHashMap<String, AutomaticKnowledgeCommit>? = null
    private var multiWorldBuildings: LinkedHashMap<String, BuildingCommit>? = null
    val vision: Map<String, VisionSnapshot>? get() = knowledge?.views ?: state.automaticVisionSnapshots

    fun stageKnowledge(next: AutomaticKnowledgeCommit?) { knowledge = next }
    fun stageBuildings(next: BuildingCommit?) { buildings = next }

    fun stageSubWorldKnowledge(worldId: String, next: AutomaticKnowledgeCommit?) {
        if (next == null) return
        val map = multiWorldKnowledge ?: LinkedHashMap<String, AutomaticKnowledgeCommit>(4).also { multiWorldKnowledge = it }
        map.put(worldId, next)?.stores?.values?.forEach { it.close() }
    }

    fun stageSubWorldBuildings(worldId: String, next: BuildingCommit?) {
        if (next == null) return
        val map = multiWorldBuildings ?: LinkedHashMap<String, BuildingCommit>(4).also { multiWorldBuildings = it }
        map[worldId] = next
    }

    fun stagedVisionForSubWorld(worldId: String): Map<String, VisionSnapshot>? =
        multiWorldKnowledge?.get(worldId)?.views ?: state.subWorlds?.get(worldId)?.state?.automaticVisionSnapshots

    fun publish(input: Scenario, actions: List<Action>, observe: (Long, Double, Long) -> Observation,
                materializeObservation: Boolean = true,
                worldId: String = state.committedObservation?.worldId ?: input.scenarioId,
                profiler: SimHotspotCollector? = null): Observation {
        val nextTime = state.simulationTime + step.delta
        require(nextTime.isFinite()) { "Simulation time must remain finite" }
        val contactStart = if (profiler != null) System.nanoTime() else 0L
        if (state.subWorlds == null) {
            translations.finish(state.units.values, motionSamples, state.landingOccupancy)
        }
        val publishStart = if (profiler != null) {
            val now = System.nanoTime()
            profiler.addNanos(SimHotspotStage.SIM_CONTACT, now - contactStart)
            now
        } else 0L
        MarkerDisplayState.authorizeSpatialSounds(this, input)
        state.validate(input)
        val nextRevision = state.revision + 1L
        val committedMotion = motionSamples?.let { checkNotNull(state.motionDiagnostics) }
        val observation = state.publication.publish(
            input, worldId, step, nextTime, nextRevision, materializeObservation, observe,
        )
        val swMap = state.subWorlds
        if (swMap == null) {
            state.pendingKnowledgeDiscoveries.clear()
            knowledge?.let {
                state.knowledgeStores = it.stores
                state.automaticVisionSnapshots = it.views
                state.automaticVisionState = it.visionState
                state.scriptEdges?.committedSight(state, state, state.activeSubWorldId, it.sightMap)
                state.fogBuildingGhosts = it.fogBuildingGhosts
                state.pendingKnowledgeDiscoveries.putAll(it.discoveries)
            }
            buildings?.let {
                state.buildingTerrain = it.truth
                state.buildingKnowledge = it.owners
                state.pendingBuildingDiscoveries = it.discoveries
            }
            state.slots.taskGroups.prune(state.queuedTaskGroups, state.slots)
        } else {
            SubWorldStateMount.syncMounted(state)
            multiWorldKnowledge?.forEach { (wid, commit) ->
                val slot = swMap[wid] ?: return@forEach
                val inner = slot.state
                if (slot.destroyed) {
                    commit.stores.values.forEach { it.close() }
                    return@forEach
                }
                inner.pendingKnowledgeDiscoveries.clear()
                inner.knowledgeStores = commit.stores
                inner.automaticVisionSnapshots = commit.views
                inner.automaticVisionState = commit.visionState
                state.scriptEdges?.committedSight(state, inner, wid, commit.sightMap)
                inner.fogBuildingGhosts = commit.fogBuildingGhosts
                inner.pendingKnowledgeDiscoveries.putAll(commit.discoveries)
            }
            multiWorldBuildings?.forEach { (wid, commit) ->
                val slot = swMap[wid] ?: return@forEach
                val inner = slot.state
                if (slot.destroyed) return@forEach
                inner.buildingTerrain = commit.truth
                inner.buildingKnowledge = commit.owners
                inner.pendingBuildingDiscoveries = commit.discoveries
            }
            for (slot in swMap.values) {
                if (!slot.sharedDormant) {
                    slot.state.slots.taskGroups.prune(slot.state.queuedTaskGroups, slot.state.slots)
                }
            }
            val defaultSlot = swMap[input.defaultWorldId] ?: swMap.values.first()
            SubWorldStateMount.mountInto(state, defaultSlot)
        }
        if (actions.isNotEmpty()) {
            state.scheduledActions.removeAll(actions.toSet())
            for (act in actions) {
                state.scheduledActionGroups.remove(act)
                state.scheduledActionBatchTokens.remove(act)
                state.scheduledActionWorlds.remove(act)
            }
        }
        if (!state.hasAdvanced || state.firstCommittedStep < 0L) {
            state.firstCommittedStep = step.stepIndex
        }
        state.stepIndex = step.stepIndex
        state.hasAdvanced = true
        state.simulationTime = nextTime
        state.revision = nextRevision
        motionSamples?.let { checkNotNull(committedMotion).addAll(it) }
        routeContinuationSamples?.let { checkNotNull(state.routeContinuationDiagnostics).addAll(it) }
        planningWorkSample?.let { checkNotNull(state.planningWorkDiagnostics).add(it) }
        if (profiler != null) profiler.addNanos(SimHotspotStage.SIM_FORK_COMMIT, System.nanoTime() - publishStart)
        return observation
    }

    fun releasePreviousKnowledge(previous: StepState) {
        if (knowledge != null) previous.knowledgeStores?.values?.forEach { it.close() }
        val prevSubs = previous.subWorlds ?: return
        for ((wid, slot) in prevSubs) {
            if (multiWorldKnowledge?.containsKey(wid) == true || state.subWorlds?.get(wid)?.destroyed == true) {
                slot.state.knowledgeStores?.values?.forEach { it.close() }
            }
        }
    }

    fun abort() {
        state.restoreTemporaryVisionRollback()
        knowledge?.stores?.values?.forEach { it.close() }
        multiWorldKnowledge?.values?.forEach { commit -> commit.stores.values.forEach { it.close() } }
    }
}

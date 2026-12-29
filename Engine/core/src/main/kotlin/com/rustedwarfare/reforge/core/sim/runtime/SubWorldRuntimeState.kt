package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.navigation.PathSearchRollback
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RegionTransferLink
import com.rustedwarfare.reforge.core.sim.Scenario

/**
 * Queued step-end transfer request stored inside [StepState.pendingTransfers].
 * Both same-world and cross-world `/tp` commands and strip-region auto-transfers funnel through
 * this mailbox so no sub-world mutates another sub-world's entity table mid-step (`ENG-P039-003`).
 */
internal data class PendingUnitTransfer(
    val requestSequence: Long,
    val unitId: String,
    val sourceWorldId: String,
    val sourceObjectName: String?,
    val targetWorldId: String,
    val targetObjectName: String?,
    val targetPoint: Position?,
    val deadzoneTiles: Double,
    val fromRegionLinkId: String? = null,
    val respectSourceHysteresis: Boolean = false,
)

/**
 * Spatial hysteresis lock protecting a unit that just landed in a target region from immediately
 * re-triggering that region until its centroid fully exits the region expanded by [deadzonePx]
 * (default `3` tiles = `60.0` world pixels).
 */
internal data class HysteresisLock(
    val regionKey: String,
    val worldId: String,
    val shape: MapObjectShape,
    val deadzonePx: Double,
    val landedAtStep: Long,
)

/**
 * Per-sub-world isolated simulation container owned by [StepState.subWorlds] ONLY when
 * `Scenario.isMultiWorld` is true (`worlds.size >= 2`). Single-world scenarios leave
 * `StepState.subWorlds == null` for a zero-overhead fast path.
 */
internal class SubWorldSlot(
    val worldId: String,
    val map: MapDefinition,
    val wakeOnEnter: Boolean,
    var awake: Boolean,
    var steppedSteps: Long = 0L,
    var state: StepState = StepState(),
    var sleeping: Boolean = false,
    var hideTab: Boolean = false,
    var destroyed: Boolean = false,
    /** True when [state] is a read-only shared reference to an frozen or empty dormant slot in a prior candidate. */
    var sharedDormant: Boolean = false,
) {
    val frozen: Boolean get() = sleeping || destroyed

    fun isDormantForStep(hasPendingForWorld: Boolean): Boolean =
        frozen || wakeOnEnter && !awake && !hasPendingForWorld && state.units.isEmpty() && state.projectiles.isEmpty()

    fun ensureMutable(planningRollback: PathSearchRollback, recycleFrom: StepState? = null): StepState {
        if (!sharedDormant) return state
        val forked = state.fork(planningRollback, recycleFrom = recycleFrom)
        state = forked
        sharedDormant = false
        return forked
    }

    fun fork(planningRollback: PathSearchRollback, recycleFrom: SubWorldSlot? = null): SubWorldSlot {
        // Zero-allocation fast path for explicitly frozen stages and empty wake_on_enter sub-worlds.
        if (frozen || wakeOnEnter && !awake && state.units.isEmpty() && state.projectiles.isEmpty()) {
            // Mark source slot shared too so previous.state.prepareForRecycle() never wipes the shared dormant state.
            sharedDormant = true
            val reused = recycleFrom?.takeIf { it.worldId == worldId && it.map === map }
            if (reused != null) {
                reused.sleeping = sleeping
                reused.destroyed = destroyed
                reused.hideTab = hideTab
                reused.awake = false
                reused.steppedSteps = steppedSteps
                reused.state = state
                reused.sharedDormant = true
                return reused
            }
            return SubWorldSlot(
                worldId = worldId,
                map = map,
                wakeOnEnter = wakeOnEnter,
                awake = false,
                steppedSteps = steppedSteps,
                state = state,
                sharedDormant = true,
                sleeping = sleeping,
                destroyed = destroyed,
                hideTab = hideTab,
            )
        }
        val recycleState = recycleFrom?.takeIf {
            !it.sharedDormant && it.state !== state && it.state.canSafelyRecycle()
        }?.state
        val forkedState = state.fork(planningRollback, recycleFrom = recycleState)
        val dst = recycleFrom?.takeIf { it.worldId == worldId && it.map === map }
        return if (dst != null) {
            dst.sleeping = false
            dst.destroyed = false
            dst.hideTab = false
            dst.awake = awake
            dst.steppedSteps = steppedSteps
            dst.state = forkedState
            dst.sharedDormant = false
            dst
        } else {
            SubWorldSlot(
                worldId = worldId,
                map = map,
                wakeOnEnter = wakeOnEnter,
                awake = awake,
                steppedSteps = steppedSteps,
                state = forkedState,
                sharedDormant = false,
            )
        }
    }

    fun prepareForRecycle() {
        if (!sharedDormant) {
            state.prepareForRecycle()
        }
    }
}

/**
 * Zero-allocation pointer-swap mount/unmount between an outer multi-world [StepState] and one
 * [SubWorldSlot.state], allowing all 50+ existing single-world subsystems to operate strictly
 * inside the mounted sub-world with physical isolation and zero cross-world leaks.
 */
internal object SubWorldStateMount {
    fun mountInto(outer: StepState, slot: SubWorldSlot) {
        val inner = slot.state
        outer.activeSubWorldId = slot.worldId
        outer.slots = inner.slots
        outer.units = inner.units
        outer.projectiles = inner.projectiles
        outer.temporaryVision = inner.temporaryVision
        outer.missileTargets = inner.missileTargets
        outer.spatialIndex = inner.spatialIndex
        outer.buildingTerrain = inner.buildingTerrain
        outer.buildingKnowledge = inner.buildingKnowledge
        outer.pendingBuildingDiscoveries = inner.pendingBuildingDiscoveries
        outer.movePlanning = inner.movePlanning
        outer.flowFields = inner.flowFields
        outer.pendingFlowStart = inner.pendingFlowStart
        outer.gateWorkDeferred = inner.gateWorkDeferred
        outer.driverPassages = inner.driverPassages
        outer.passageTracker = inner.passageTracker
        outer.landingOccupancy = inner.landingOccupancy
        outer.landingsShortOfBudget = inner.landingsShortOfBudget
        outer.landingSites = inner.landingSites
        outer.factoryStagingGroups = inner.factoryStagingGroups
        outer.factoryRallyGroups = inner.factoryRallyGroups
        outer.terrainSpace = inner.terrainSpace
        outer.attachedUnitIds = inner.attachedUnitIds
        outer.knowledgeStores = inner.knowledgeStores
        outer.automaticVisionSnapshots = inner.automaticVisionSnapshots
        outer.automaticVisionState = inner.automaticVisionState
        outer.pendingKnowledgeDiscoveries = inner.pendingKnowledgeDiscoveries
        outer.queuedTaskGroups = inner.queuedTaskGroups
        outer.activeBeamsBySource = inner.activeBeamsBySource
        outer.interceptableDirty = inner.interceptableDirty
        outer.interceptableIndex = inner.interceptableIndex
        outer.inFlightNuclearCount = inner.inFlightNuclearCount
        outer.hasVisibilityMetadataUnits = inner.hasVisibilityMetadataUnits
        outer.blueprintPool = inner.blueprintPool
        outer.destroyedBuildingLog = inner.destroyedBuildingLog
        outer.fogBuildingGhosts = inner.fogBuildingGhosts
        outer.lastScheduledBlueprintRevision = inner.lastScheduledBlueprintRevision
        outer.wreckDeathSteps = inner.wreckDeathSteps
        outer.cohortMissions = inner.cohortMissions
        outer.playableZoneMask = inner.playableZoneMask
        outer.tileDeltaTable = inner.tileDeltaTable
    }

    fun syncFrom(outer: StepState, slot: SubWorldSlot) {
        val inner = slot.state
        inner.slots = outer.slots
        inner.units = outer.units
        inner.projectiles = outer.projectiles
        inner.temporaryVision = outer.temporaryVision
        inner.missileTargets = outer.missileTargets
        inner.spatialIndex = outer.spatialIndex
        inner.buildingTerrain = outer.buildingTerrain
        inner.buildingKnowledge = outer.buildingKnowledge
        inner.pendingBuildingDiscoveries = outer.pendingBuildingDiscoveries
        inner.movePlanning = outer.movePlanning
        inner.flowFields = outer.flowFields
        inner.pendingFlowStart = outer.pendingFlowStart
        inner.gateWorkDeferred = outer.gateWorkDeferred
        inner.driverPassages = outer.driverPassages
        inner.passageTracker = outer.passageTracker
        inner.landingOccupancy = outer.landingOccupancy
        inner.landingsShortOfBudget = outer.landingsShortOfBudget
        inner.landingSites = outer.landingSites
        inner.factoryStagingGroups = outer.factoryStagingGroups
        inner.factoryRallyGroups = outer.factoryRallyGroups
        inner.terrainSpace = outer.terrainSpace
        inner.attachedUnitIds = outer.attachedUnitIds
        inner.knowledgeStores = outer.knowledgeStores
        inner.automaticVisionSnapshots = outer.automaticVisionSnapshots
        inner.automaticVisionState = outer.automaticVisionState
        inner.pendingKnowledgeDiscoveries = outer.pendingKnowledgeDiscoveries
        inner.queuedTaskGroups = outer.queuedTaskGroups
        inner.activeBeamsBySource = outer.activeBeamsBySource
        inner.interceptableDirty = outer.interceptableDirty
        inner.interceptableIndex = outer.interceptableIndex
        inner.inFlightNuclearCount = outer.inFlightNuclearCount
        inner.hasVisibilityMetadataUnits = outer.hasVisibilityMetadataUnits
        inner.blueprintPool = outer.blueprintPool
        inner.destroyedBuildingLog = outer.destroyedBuildingLog
        inner.fogBuildingGhosts = outer.fogBuildingGhosts
        inner.lastScheduledBlueprintRevision = outer.lastScheduledBlueprintRevision
        inner.wreckDeathSteps = outer.wreckDeathSteps
        inner.cohortMissions = outer.cohortMissions
        inner.playableZoneMask = outer.playableZoneMask
        inner.tileDeltaTable = outer.tileDeltaTable
    }

    fun copyGlobalCountersToInner(outer: StepState, inner: StepState) {
        inner.combatFrame = outer.combatFrame
        inner.actionClock = outer.actionClock
        inner.nextObjectId = outer.nextObjectId
        inner.lastBirthSerial = outer.lastBirthSerial
        inner.stepIndex = outer.stepIndex
        inner.firstCommittedStep = outer.firstCommittedStep
        inner.simulationTime = outer.simulationTime
        inner.hasAdvanced = outer.hasAdvanced
        inner.revision = outer.revision
        inner.forkEpoch = outer.forkEpoch
    }

    fun syncMounted(outer: StepState) {
        val map = outer.subWorlds ?: return
        val slot = map[outer.activeSubWorldId] ?: return
        if (!slot.sharedDormant) {
            syncFrom(outer, slot)
        }
    }

    fun switchTo(outer: StepState, targetWorldId: String): SubWorldSlot {
        val map = checkNotNull(outer.subWorlds) { "Not a multi-world StepState" }
        val target = checkNotNull(map[targetWorldId]) { "Unknown sub-world '$targetWorldId'" }
        if (outer.activeSubWorldId == targetWorldId) {
            return target
        }
        syncMounted(outer)
        mountInto(outer, target)
        return target
    }

    fun findUnitWorldId(outer: StepState, unitId: String): String? {
        val map = outer.subWorlds
        if (map == null) {
            return if (unitId in outer.units) outer.activeSubWorldId else null
        }
        if (unitId in outer.units) return outer.activeSubWorldId
        for ((wid, slot) in map) {
            if (wid == outer.activeSubWorldId) continue
            if (unitId in slot.state.units) return wid
        }
        return null
    }

    fun findUnit(outer: StepState, unitId: String): MutableUnit? {
        val map = outer.subWorlds
        if (map == null) return outer.units[unitId]
        outer.units[unitId]?.let { return it }
        for ((wid, slot) in map) {
            if (wid == outer.activeSubWorldId) continue
            slot.state.units[unitId]?.let { return it }
        }
        return null
    }

    fun forEachSubWorldUnits(outer: StepState, action: (String, Map<String, MutableUnit>) -> Unit) {
        val map = outer.subWorlds
        if (map == null) {
            action(outer.activeSubWorldId, outer.units)
            return
        }
        syncMounted(outer)
        for ((wid, slot) in map) {
            action(wid, slot.state.units)
        }
    }

    fun forkHysteresisLocks(
        source: Map<String, MutableMap<String, HysteresisLock>>,
        dst: MutableMap<String, MutableMap<String, HysteresisLock>>,
    ) {
        dst.clear()
        for ((unitId, locks) in source) {
            if (locks.isNotEmpty()) {
                dst[unitId] = LinkedHashMap(locks)
            }
        }
    }

    fun forkRegionLinks(
        source: List<RegionTransferLink>,
        dst: MutableList<RegionTransferLink>,
    ) {
        dst.clear()
        for (i in source.indices) {
            dst.add(source[i])
        }
    }

    fun validateRegionLink(scenario: Scenario, link: RegionTransferLink) {
        require(link.linkId.isNotBlank()) { "RegionTransferLink.linkId must not be blank" }
        require(link.deadzoneTiles.isFinite() && link.deadzoneTiles >= 0.0) {
            "RegionTransferLink.deadzoneTiles must be finite and >= 0: ${link.deadzoneTiles}"
        }
        val srcSub = requireNotNull(scenario.subWorld(link.sourceWorldId)) {
            "Unknown source sub-world '${link.sourceWorldId}' in RegionTransferLink '${link.linkId}'"
        }
        val dstSub = requireNotNull(scenario.subWorld(link.targetWorldId)) {
            "Unknown target sub-world '${link.targetWorldId}' in RegionTransferLink '${link.linkId}'"
        }
        requireNotNull(srcSub.map.findMapObjectByName(link.sourceObjectName)) {
            "Unknown source MapObject '${link.sourceObjectName}' in sub-world '${link.sourceWorldId}'"
        }
        requireNotNull(dstSub.map.findMapObjectByName(link.targetObjectName)) {
            "Unknown target MapObject '${link.targetObjectName}' in sub-world '${link.targetWorldId}'"
        }
    }
}

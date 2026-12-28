package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.content.PlayableZoneMask
import com.rustedwarfare.reforge.core.sim.RegionTransferLink
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.runtime.HysteresisLock
import com.rustedwarfare.reforge.core.sim.runtime.PendingUnitTransfer
import com.rustedwarfare.reforge.core.sim.runtime.PendingZoneMutation
import com.rustedwarfare.reforge.core.sim.runtime.StageAccess
import com.rustedwarfare.reforge.core.sim.runtime.accessFor
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount

/**
 * `RWRESAVE FORMAT = 3` multi-world, `PlayableZoneMask`, multi-layer sparse `Tile Delta` patch table,
 * and step-end transfer / spatial hysteresis deadzone persistence (`ADR-031 §7` / `ENG-P040-006`).
 */
internal fun StateWriter.writePlayableZoneMask(mask: PlayableZoneMask?) {
    optional(mask) { m ->
        stream.int(m.widthTiles)
        stream.int(m.heightTiles)
        stream.long(m.revision)
        val cells = m.copyCells()
        val packed = ByteArray((cells.size + 7) ushr 3)
        for (i in cells.indices) {
            if (cells[i]) packed[i ushr 3] = (packed[i ushr 3].toInt() or (1 shl (i and 7))).toByte()
        }
        stream.int(packed.size)
        stream.block(packed, packed.size)
    }
}

internal fun StateReader.readPlayableZoneMask(): PlayableZoneMask? = optional {
    val w = stream.int()
    val h = stream.int()
    require(w == terrain.widthTiles && h == terrain.heightTiles) { "PlayableZoneMask dimensions mismatch" }
    val revision = stream.long().also { require(it >= 0L) }
    val cellCount = w * h
    val expectedBytes = (cellCount + 7) ushr 3
    val packedLen = stream.int()
    require(packedLen == expectedBytes) { "PlayableZoneMask packed byte length mismatch" }
    val packed = ByteArray(packedLen)
    stream.block(packed, packedLen)
    val cells = BooleanArray(cellCount) { i ->
        (packed[i ushr 3].toInt() and (1 shl (i and 7))) != 0
    }
    PlayableZoneMask.fromBooleanArray(w, h, cells, revision)
}

internal fun StateWriter.writeMultiWorldTransfersAndLocks(state: StepState) {
    stream.string(state.activeSubWorldId)
    stream.long(state.totalCompletedTransfers)
    stream.long(state.totalHysteresisSkips)
    stream.list(state.regionTransferLinks) { link ->
        string(link.linkId)
        string(link.sourceWorldId)
        string(link.sourceObjectName)
        string(link.targetWorldId)
        string(link.targetObjectName)
        double(link.deadzoneTiles)
    }
    stream.map(state.transferHysteresisLocks.toSortedMap()) { unitId, locksByKey ->
        string(unitId)
        map(locksByKey.toSortedMap()) { regionKey, lock ->
            string(regionKey)
            string(lock.regionKey)
            string(lock.worldId)
            writeMapObjectShapeRaw(lock.shape)
            double(lock.deadzonePx)
            long(lock.landedAtStep)
        }
    }
    stream.list(state.pendingTransfers) { req ->
        long(req.requestSequence)
        string(req.unitId)
        string(req.sourceWorldId)
        optional(req.sourceObjectName) { string(it) }
        string(req.targetWorldId)
        optional(req.targetObjectName) { string(it) }
        optional(req.targetPoint) { writePosition(it) }
        double(req.deadzoneTiles)
        optional(req.fromRegionLinkId) { string(it) }
        boolean(req.respectSourceHysteresis)
    }
    stream.list(state.pendingZoneMutations) { mut ->
        string(mut.worldId)
        string(mut.objectName)
        boolean(mut.unlock)
    }
}

internal fun StateReader.readMultiWorldTransfersAndLocks(state: StepState): String {
    fun nonBlank(raw: String, field: String): String =
        raw.also { require(it.isNotBlank()) { "Blank checkpoint field '$field'" } }
    fun nonNegativeFinite(raw: Double, field: String): Double =
        raw.also { require(it.isFinite() && it >= 0.0) { "Invalid negative/non-finite '$field': $it" } }

    val savedActiveWorldId = nonBlank(stream.string(), "activeSubWorldId")
    state.totalCompletedTransfers = stream.long().also { require(it >= 0L) }
    state.totalHysteresisSkips = stream.long().also { require(it >= 0L) }
    state.regionTransferLinks.clear()
    state.regionTransferLinks.addAll(
        stream.list {
            RegionTransferLink(
                linkId = nonBlank(string(), "linkId"),
                sourceWorldId = nonBlank(string(), "sourceWorldId"),
                sourceObjectName = nonBlank(string(), "sourceObjectName"),
                targetWorldId = nonBlank(string(), "targetWorldId"),
                targetObjectName = nonBlank(string(), "targetObjectName"),
                deadzoneTiles = nonNegativeFinite(double(), "deadzoneTiles"),
            )
        },
    )
    state.transferHysteresisLocks.clear()
    val rawLocks = stream.map {
        val unitId = nonBlank(string(), "lock.unitId")
        val inner = map {
            val mapKey = nonBlank(string(), "lock.mapKey")
            val lock = HysteresisLock(
                regionKey = nonBlank(string(), "lock.regionKey"),
                worldId = nonBlank(string(), "lock.worldId"),
                shape = readMapObjectShapeRaw(),
                deadzonePx = nonNegativeFinite(double(), "lock.deadzonePx"),
                landedAtStep = long().also { require(it >= 0L) { "Negative lock.landedAtStep: $it" } },
            )
            mapKey to lock
        }
        unitId to LinkedHashMap(inner)
    }
    state.transferHysteresisLocks.putAll(rawLocks)
    state.pendingTransfers.clear()
    state.pendingTransfers.addAll(
        stream.list {
            PendingUnitTransfer(
                requestSequence = long().also { require(it >= 0L) { "Negative transfer.requestSequence: $it" } },
                unitId = nonBlank(string(), "transfer.unitId"),
                sourceWorldId = nonBlank(string(), "transfer.sourceWorldId"),
                sourceObjectName = optional { nonBlank(string(), "transfer.sourceObjectName") },
                targetWorldId = nonBlank(string(), "transfer.targetWorldId"),
                targetObjectName = optional { nonBlank(string(), "transfer.targetObjectName") },
                targetPoint = optional { readPosition() },
                deadzoneTiles = nonNegativeFinite(double(), "transfer.deadzoneTiles"),
                fromRegionLinkId = optional { nonBlank(string(), "transfer.fromRegionLinkId") },
                respectSourceHysteresis = boolean(),
            )
        },
    )
    state.pendingZoneMutations.clear()
    state.pendingZoneMutations.addAll(
        stream.list {
            PendingZoneMutation(
                worldId = nonBlank(string(), "zoneMutation.worldId"),
                objectName = nonBlank(string(), "zoneMutation.objectName"),
                unlock = boolean(),
            )
        },
    )
    return savedActiveWorldId
}

internal fun StateWriter.writeAllSubWorlds(context: SimulationContext, root: Scenario) {
    val state = context.currentStepState
    val swMap = state.subWorlds
    if (swMap == null) {
        stream.int(1)
        stream.string(root.defaultWorldId)
        stream.boolean(true)
        stream.long(state.stepIndex)
        writeSubWorldBody(context, state)
        return
    }
    SubWorldStateMount.syncMounted(state)
    val ordered = root.subWorlds
    stream.int(ordered.size)
    for (sw in ordered) {
        val slot = checkNotNull(swMap[sw.worldId])
        stream.string(sw.worldId)
        stream.boolean(slot.destroyed)
        if (slot.destroyed) continue
        stream.boolean(slot.sleeping)
        stream.boolean(slot.hideTab)
        stream.boolean(slot.awake)
        stream.long(slot.steppedSteps)
        context.subWorldCoordinator.withMountedSubWorld(sw.worldId) {
            writeSubWorldBody(context, state)
        }
    }
}

internal fun StateReader.readAllSubWorlds(
    context: SimulationContext,
    root: Scenario,
    savedActiveWorldId: String,
) {
    val state = context.currentStepState
    val swMap = state.subWorlds
    val count = stream.int()
    if (swMap == null) {
        require(count == 1) { "Single-world scenario cannot restore $count sub-worlds" }
        val wid = stream.string()
        require(wid == root.defaultWorldId) { "World id mismatch: $wid != ${root.defaultWorldId}" }
        require(savedActiveWorldId == root.defaultWorldId) {
            "Active world id mismatch: $savedActiveWorldId != ${root.defaultWorldId}"
        }
        stream.boolean() // awake
        stream.long().also { require(it >= 0L) { "Negative steppedSteps: $it" } }
        readSubWorldBody(context, state, wid, root)
        context.subWorldCoordinator.syncViewsWithCurrentState()
        // Validate all bodies after restoration of instance stat limits in readWorldInternal.
        return
    }
    require(count == root.subWorlds.size) { "Sub-world count mismatch: $count != ${root.subWorlds.size}" }
    require(savedActiveWorldId in swMap) { "Unknown saved activeSubWorldId '$savedActiveWorldId'" }
    val seenWorlds = HashSet<String>(count * 2)
    repeat(count) {
        val wid = stream.string()
        require(seenWorlds.add(wid)) { "Duplicate sub-world '$wid' in checkpoint" }
        require(wid in swMap) { "Unknown sub-world '$wid'" }
        val slot = swMap.getValue(wid)
        if (stream.boolean()) {
            slot.state.knowledgeStores?.values?.forEach { it.close() }
            slot.state = StepState(activeSubWorldId = wid)
            slot.destroyed = true
            slot.hideTab = true
            slot.awake = false
            if (state.activeSubWorldId == wid) SubWorldStateMount.mountInto(state, slot)
            return@repeat
        }
        slot.sleeping = stream.boolean()
        slot.hideTab = stream.boolean()
        val awake = stream.boolean()
        require(if (slot.sleeping) !awake else !slot.hideTab)
        val steppedSteps = stream.long().also { require(it >= 0L) { "Negative steppedSteps for '$wid': $it" } }
        context.subWorldCoordinator.ensureSlotMutableAndMounted(wid, wake = false)
        readSubWorldBody(context, state, wid, root)
        SubWorldStateMount.syncFrom(state, slot)
        slot.awake = awake
        slot.steppedSteps = steppedSteps
    }
    require(swMap.values.any { !it.frozen })
    context.subWorldCoordinator.mount(savedActiveWorldId)
    context.subWorldCoordinator.syncViewsWithCurrentState()
}

private fun StateWriter.writeSubWorldBody(context: SimulationContext, state: StepState) {
    resetWorldScopedRefs()
    writePlayableZoneMask(state.playableZoneMask)
    writeSubWorldTileDeltaTable(state.tileDeltaTable)
    writeConstructionBlueprintPool(state.blueprintPool)
    writeDestroyedBuildingLog(state.destroyedBuildingLog)
    stream.long(state.lastScheduledBlueprintRevision)
    stream.map(state.queuedTaskGroups.toSortedMap()) { id, request -> string(id); group(request) }
    stream.map(state.factoryRallyGroups.toSortedMap()) { id, request -> string(id); group(request) }
    stream.map(state.factoryStagingGroups.toSortedMap()) { id, request -> string(id); group(request) }
    writeEntities(state)
    writeCohortMissionRegistry(state.cohortMissions)
    writeSight(context)
    writeIndex(state)
    writeNavigation(state)
    writeExclusions()
    writeSurvey(state.driverPassages)
}

private fun StateReader.readSubWorldBody(
    context: SimulationContext,
    state: StepState,
    worldId: String,
    root: Scenario,
) {
    resetWorldScopedRefs()
    terrain = root.mapForWorld(worldId)
    val restoredMask = readPlayableZoneMask()
    val restoredTileDeltas = readSubWorldTileDeltaTable()
    state.playableZoneMask = restoredMask
    state.tileDeltaTable = restoredTileDeltas
    val updatedScenario = context.subWorldCoordinator.updateSubWorldTerrain(worldId, restoredTileDeltas, restoredMask)
    terrain = updatedScenario.map

    state.blueprintPool = readConstructionBlueprintPool()
    state.destroyedBuildingLog = readDestroyedBuildingLog()
    state.lastScheduledBlueprintRevision = stream.long()
    state.queuedTaskGroups.clear()
    state.queuedTaskGroups.putAll(stream.map { string() to group() })
    state.factoryRallyGroups.clear()
    state.factoryRallyGroups.putAll(stream.map { string() to group() })
    state.factoryStagingGroups.clear()
    state.factoryStagingGroups.putAll(stream.map { string() to group() })
    readEntities(state)
    state.rebuildSlots(root.players)
    state.cohortMissions = readCohortMissionRegistry()
    readSight(context)
    readIndex(state)
    readNavigation(state)
    readExclusions()
    readSurvey(state.driverPassages)
}

internal fun StateWriter.writeStageAccess(state: StepState) {
    stream.map(state.stageAccess) { player, access ->
        string(player)
        list(access.labels.entries.toList()) { item ->
            string(item.key)
            optional(item.value) { string(it) }
        }
        map(access.redirects) { from, to -> string(from); string(to) }
    }
}

internal fun StateReader.readStageAccess(state: StepState, root: Scenario) {
    state.stageAccess = stream.map {
        val player = string()
        require(root.players.any { it.playerId == player })
        val grants = list {
            val id = string()
            require(root.subWorld(id) != null && state.subWorlds?.get(id)?.destroyed != true)
            id to optional { string() }
        }
        val labels = grants.toMap()
        require(labels.size == grants.size)
        player to StageAccess(labels, map { string() to string() })
    }
    for (seat in root.players) {
        val visible = state.accessFor(root, seat.playerId)
        require(visible.labels.isNotEmpty())
        require(visible.redirects.all { (from, to) ->
            root.subWorld(from) != null && from !in visible.labels && to in visible.labels
        })
    }
}

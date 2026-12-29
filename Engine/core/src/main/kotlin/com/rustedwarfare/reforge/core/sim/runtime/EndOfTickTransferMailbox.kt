package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.MapObjectVertex
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.navigation.CenterTerrain
import com.rustedwarfare.reforge.core.navigation.PathSearchRollback
import com.rustedwarfare.reforge.core.navigation.SpatialLayer
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.navigation.UnitNavigationState
import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.combat.MissileTargetIndex
import com.rustedwarfare.reforge.core.sim.tactics.UnitTaskQueue
import com.rustedwarfare.reforge.core.sim.units.UnitAttachments
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

internal data class TransferArrivalRecord(
    val unitId: String,
    val targetWorldId: String,
    val targetObjectName: String?,
)

internal data class TransferSettlementSummary(
    val transferredUnitIds: List<String>,
    val rejectedUnitIds: List<String>,
    val affectedWorldIds: Set<String>,
    val skippedByHysteresisCount: Int,
    val arrivals: List<TransferArrivalRecord> = emptyList(),
)

/**
 * Authoritative step-end transfer mailbox, strip-rectangle normalized relative mapper,
 * deterministic radial/spiral legal placement solver, and spatial hysteresis deadzone guard
 * (`ADR-031 §2` / `ENG-P039-003`).
 */
internal object EndOfTickTransferMailbox {
    private const val REGION_KEY_SEP = ':'
    private const val RADIAL_STEP_MIN = 8.0
    private const val RADIAL_STEP_MAX = 16.0
    private const val POINT_SEARCH_MAX_RADIUS = 80.0
    private const val RECT_SEARCH_MAX_RADIUS = 240.0

    fun regionKey(worldId: String, objectName: String): String = "$worldId$REGION_KEY_SEP$objectName"

    /**
     * Evaluates active hysteresis locks for all alive units across all worlds.
     * Unlocks a lock once `currentStep > lock.landedAtStep` and the unit's centroid has fully
     * exited the target region expanded by `deadzonePx` (default `60.0` world pixels).
     */
    fun refreshHysteresisLocks(state: StepState, currentStep: Long) {
        val allLocks = state.transferHysteresisLocks
        if (allLocks.isEmpty()) return
        val unitIter = allLocks.entries.iterator()
        while (unitIter.hasNext()) {
            val (unitId, unitLocks) = unitIter.next()
            val unit = SubWorldStateMount.findUnit(state, unitId)
            if (unit == null || !unit.alive || unit.reclaimed || unit.deathPending) {
                unitIter.remove()
                continue
            }
            val lockIter = unitLocks.entries.iterator()
            while (lockIter.hasNext()) {
                val (_, lock) = lockIter.next()
                if (state.subWorlds?.get(lock.worldId)?.frozen == true) continue
                if (unit.worldId != lock.worldId) {
                    lockIter.remove()
                } else if (currentStep > lock.landedAtStep &&
                    !isInsideExpandedEnvelope(lock.shape, lock.deadzonePx, unit.position.x, unit.position.y)
                ) {
                    lockIter.remove()
                }
            }
            if (unitLocks.isEmpty()) {
                unitIter.remove()
            }
        }
    }

    fun isLockedForRegion(state: StepState, unitId: String, worldId: String, objectName: String): Boolean {
        val locks = state.transferHysteresisLocks[unitId] ?: return false
        return regionKey(worldId, objectName) in locks
    }

    /**
     * Evaluates registered bidirectional/directional strip [com.rustedwarfare.reforge.core.sim.RegionTransferLink]s
     * at step end and enqueues matching eligible units into [StepState.pendingTransfers].
     */
    fun evaluateRegionTransferLinks(
        context: SimulationContext,
        state: StepState,
        rootScenario: Scenario,
    ): Int {
        val links = state.regionTransferLinks
        if (links.isEmpty()) return 0
        var skippedByHysteresis = 0
        val alreadyQueued = HashSet<String>(state.pendingTransfers.size * 2 + 4)
        for (i in state.pendingTransfers.indices) {
            alreadyQueued.add(state.pendingTransfers[i].unitId)
        }
        var nextSeq = state.pendingTransfers.size.toLong() + 1L
        SubWorldStateMount.syncMounted(state)
        for (li in links.indices) {
            val link = links[li]
            if (state.subWorlds?.get(link.sourceWorldId)?.frozen == true ||
                state.subWorlds?.get(link.targetWorldId)?.frozen == true) continue
            val srcUnits = unitsMapForWorld(state, link.sourceWorldId) ?: continue
            if (srcUnits.isEmpty()) continue
            val srcMap = effectiveMapForWorld(context, state, rootScenario, link.sourceWorldId)
            val srcObj = srcMap.findMapObjectByName(link.sourceObjectName) ?: continue
            for (unit in srcUnits.values) {
                if (!isEligiblePrimaryTransferUnit(unit)) continue
                if (PlayableZoneRuntime.isUnitDormant(unit, srcUnits, srcMap)) continue
                if (unit.unitId in alreadyQueued) continue
                if (!srcObj.shape.containsPoint(unit.position.x, unit.position.y)) continue
                if (isLockedForRegion(state, unit.unitId, link.sourceWorldId, link.sourceObjectName)) {
                    skippedByHysteresis++
                    continue
                }
                alreadyQueued.add(unit.unitId)
                state.pendingTransfers.add(
                    PendingUnitTransfer(
                        requestSequence = nextSeq++,
                        unitId = unit.unitId,
                        sourceWorldId = link.sourceWorldId,
                        sourceObjectName = link.sourceObjectName,
                        targetWorldId = link.targetWorldId,
                        targetObjectName = link.targetObjectName,
                        targetPoint = null,
                        deadzoneTiles = link.deadzoneTiles,
                        fromRegionLinkId = link.linkId,
                        respectSourceHysteresis = true,
                    ),
                )
            }
        }
        return skippedByHysteresis
    }

    /**
     * Atomically settles all queued [StepState.pendingTransfers] at step end in deterministic entity
     * order (`updateKey` ascending, then request sequence).
     */
    fun settleAll(
        context: SimulationContext,
        state: StepState,
        rootScenario: Scenario,
        currentStep: Long,
        planningRollback: PathSearchRollback,
    ): TransferSettlementSummary {
        if (state.pendingTransfers.isEmpty()) {
            return TransferSettlementSummary(emptyList(), emptyList(), emptySet(), 0)
        }
        SubWorldStateMount.syncMounted(state)
        val batch = ArrayList(state.pendingTransfers)
        state.pendingTransfers.clear()

        // Sort deterministically by source entity updateKey, then request sequence.
        batch.sortWith(
            compareBy<PendingUnitTransfer> {
                SubWorldStateMount.findUnit(state, it.unitId)?.updateKey ?: it.unitId
            }.thenBy { it.requestSequence },
        )

        val transferred = ArrayList<String>(batch.size)
        val arrivals = ArrayList<TransferArrivalRecord>(batch.size)
        val rejected = ArrayList<String>()
        val affectedWorlds = LinkedHashSet<String>()
        val seenUnits = HashSet<String>(batch.size * 2)
        var skippedByHysteresis = 0

        for (i in batch.indices) {
            val req = batch[i]
            if (!seenUnits.add(req.unitId)) continue
            val currentWorldId = SubWorldStateMount.findUnitWorldId(state, req.unitId)
            if (currentWorldId == null || state.subWorlds?.get(currentWorldId)?.frozen == true ||
                state.subWorlds?.get(req.targetWorldId)?.frozen == true) {
                rejected.add(req.unitId)
                continue
            }
            val srcState = subWorldStateMutable(state, currentWorldId, planningRollback)
            val unit = srcState.units[req.unitId]
            if (unit == null || !isEligiblePrimaryTransferUnit(unit)) {
                rejected.add(req.unitId)
                continue
            }
            if (req.respectSourceHysteresis && req.sourceObjectName != null &&
                isLockedForRegion(state, unit.unitId, currentWorldId, req.sourceObjectName)
            ) {
                skippedByHysteresis++
                continue
            }
            val dstSubWorld = rootScenario.subWorld(req.targetWorldId)
            if (dstSubWorld == null) {
                rejected.add(req.unitId)
                continue
            }
            val srcMap = effectiveMapForWorld(context, state, rootScenario, currentWorldId, srcState)
            val previewDstMap = effectiveMapForWorld(context, state, rootScenario, req.targetWorldId)
            val srcObj: MapObjectDefinition? = req.sourceObjectName?.let { srcMap.findMapObjectByName(it) }
            val dstObj: MapObjectDefinition? = req.targetObjectName?.let { previewDstMap.findMapObjectByName(it) }
            if (req.targetObjectName != null && dstObj == null) {
                rejected.add(req.unitId)
                continue
            }
            val desired = computeDesiredLandingPosition(unit.position, srcObj?.shape, dstObj?.shape, req.targetPoint)
            if (desired == null) {
                rejected.add(req.unitId)
                continue
            }
            val dstState = subWorldStateMutable(state, req.targetWorldId, planningRollback)
            val dstMap = effectiveMapForWorld(context, state, rootScenario, req.targetWorldId, dstState)
            val resolvedPos = findLegalLandingPosition(
                unit = unit,
                srcUnits = srcState.units,
                desired = desired,
                dstMap = dstMap,
                dstState = dstState,
                targetShape = dstObj?.shape,
                sameWorld = currentWorldId == req.targetWorldId,
            )
            if (resolvedPos == null) {
                rejected.add(req.unitId)
                continue
            }
            val applied = executeAtomicTransfer(
                context = context,
                state = state,
                rootScenario = rootScenario,
                unit = unit,
                sourceWorldId = currentWorldId,
                srcState = srcState,
                srcMap = srcMap,
                targetWorldId = req.targetWorldId,
                dstState = dstState,
                dstMap = dstMap,
                resolvedPos = resolvedPos,
                dstObj = dstObj,
                deadzoneTiles = req.deadzoneTiles,
                currentStep = currentStep,
            )
            if (!applied) {
                rejected.add(req.unitId)
                continue
            }
            transferred.add(unit.unitId)
            arrivals.add(TransferArrivalRecord(unit.unitId, req.targetWorldId, dstObj?.name ?: req.targetObjectName))
            affectedWorlds.add(currentWorldId)
            affectedWorlds.add(req.targetWorldId)
            state.pendingEvents += Event("unit-transferred", unit.unitId)
            state.totalCompletedTransfers++
        }

        if (transferred.isNotEmpty()) {
            // Re-sync mounted outer references with whichever sub-world is currently mounted.
            state.subWorlds?.get(state.activeSubWorldId)?.let { activeSlot ->
                SubWorldStateMount.mountInto(state, activeSlot)
            }
        }
        return TransferSettlementSummary(transferred, rejected, affectedWorlds, skippedByHysteresis, arrivals)
    }

    private fun executeAtomicTransfer(
        context: SimulationContext,
        state: StepState,
        rootScenario: Scenario,
        unit: MutableUnit,
        sourceWorldId: String,
        srcState: StepState,
        srcMap: MapDefinition,
        targetWorldId: String,
        dstState: StepState,
        dstMap: MapDefinition,
        resolvedPos: Position,
        dstObj: MapObjectDefinition?,
        deadzoneTiles: Double,
        currentStep: Long,
    ): Boolean {
        // Visit each member once, including occupied mount slots and carriers inside carriers.
        val members = linkedMapOf(unit.unitId to unit)
        val pending = ArrayDeque<MutableUnit>()
        pending.addLast(unit)
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            fun include(id: String) {
                val member = srcState.units.getValue(id)
                if (members.putIfAbsent(id,member) == null) pending.addLast(member)
            }
            for (id in parent.transportState?.passengerIds.orEmpty()) include(id)
            for (id in parent.attachmentIds.values) include(id)
        }
        val movedIds = members.keys
        MarkerDisplayState.prune(state, currentStep)
        if (!MarkerDisplayState.canTransfer(state, rootScenario, sourceWorldId, targetWorldId, movedIds)) return false
        val passengers = members.values.filter { it !== unit && it.attachment == null }
        val children = members.values.filter { it.attachment != null }
        val hasBuildingMoved = unit.definition.building != null ||
            passengers.any { it.definition.building != null } ||
            children.any { it.definition.building != null }

        val sameWorld = sourceWorldId == targetWorldId
        if (!sameWorld) {
            for (id in movedIds) {
                clearUnitActiveBeams(srcState, id)
                srcState.units[id]?.let { moving ->
                    moving.nav = UnitNavigationState.EMPTY
                    srcState.landingOccupancy.update(moving)
                }
                srcState.units.remove(id)
                srcState.spatialIndex.remove(id)
                srcState.attachedUnitIds.remove(id)
                srcState.movePlanning.cancel(id)
                srcState.pendingFlowStart.remove(id)
            }
            retireBeamProjectilesFrom(srcState, movedIds)
            scrubForeignCombatReferences(srcState, movedIds)
        } else {
            clearUnitActiveBeams(srcState, unit.unitId)
            for (c in children) {
                clearUnitActiveBeams(srcState, c.unitId)
            }
            retireBeamProjectilesFrom(srcState, movedIds)
            unit.nav = UnitNavigationState.EMPTY
            srcState.landingOccupancy.update(unit)
            srcState.movePlanning.cancel(unit.unitId)
            srcState.pendingFlowStart.remove(unit.unitId)
        }

        // Scrub unit's own stale routing/targeting state.
        scrubTransferredEntity(unit, targetWorldId, resolvedPos)
        for (p in passengers) {
            scrubTransferredEntity(p, targetWorldId, resolvedPos)
        }
        for (c in children) {
            scrubTransferredEntity(c, targetWorldId, resolvedPos)
            val slot = c.attachment?.slot
            if (slot != null) {
                UnitAttachments.synchronize(members.getValue(checkNotNull(c.attachment).parentId), c, slot, world = state)
            }
        }

        if (!sameWorld) {
            val dstSlot = state.subWorlds?.get(targetWorldId)
            if (dstSlot != null) {
                dstSlot.awake = true
                dstState.spatialIndex.forceStrictHardHull =
                    context.kinematicsConfig.envelopeMode == com.rustedwarfare.reforge.core.sim.EnvelopeMode.STRICT_HARD_HULL
            }
            insertOrderedByUpdateKey(dstState.units, unit)
            for (p in passengers) insertOrderedByUpdateKey(dstState.units, p)
            for (c in children) {
                insertOrderedByUpdateKey(dstState.units, c)
                dstState.attachedUnitIds.add(c.unitId)
            }
            if (state.buttons.isNotEmpty()) {
                state.buttons = state.buttons.mapValues { (_, binding) ->
                    val member = binding.display.unitId?.let(members::get)
                    if (member != null && member.objectId == binding.objectId && binding.worldId == sourceWorldId) {
                        binding.copy(worldId = targetWorldId)
                    } else binding
                }
            }
            val movedOverlays = srcState.slots.attached().filterKeys { it in movedIds }
            srcState.rebuildSlots(rootScenario.players)
            dstState.rebuildSlots(rootScenario.players)
            MarkerDisplayState.transfer(state, sourceWorldId, targetWorldId, movedIds, srcState, dstState)
            for ((id, overlay) in movedOverlays) {
                overlay.remap(dstState.slots, dstState.units)
                dstState.slots.install(dstState.units.getValue(id), overlay)
            }
            state.dynamicRules.currentScriptBusStateOrNull()?.let { bus ->
                bus.remapWorldAfterRebuildSlots(sourceWorldId, srcState)
                bus.remapWorldAfterRebuildSlots(targetWorldId, dstState)
            }
            dstState.spatialIndex.insert(unit)
            for (c in children) {
                dstState.spatialIndex.insert(c)
            }
            if (hasBuildingMoved) {
                srcState.buildingTerrain?.let { prev ->
                    srcState.buildingTerrain = BuildingTerrain.fromLive(
                        srcMap,
                        PlayableZoneRuntime.activeUnitsForBuildingTerrain(srcMap, srcState.units),
                        prev,
                    )
                }
                dstState.buildingTerrain = BuildingTerrain.fromLive(
                    dstMap,
                    PlayableZoneRuntime.activeUnitsForBuildingTerrain(dstMap, dstState.units),
                    dstState.buildingTerrain,
                )
            }
            srcState.missileTargets = srcState.missileTargets?.let { MissileTargetIndex.initial(srcMap, srcState.units.values) }
            dstState.missileTargets = if (dstState.missileTargets != null ||
                rootScenario.unitDefinitions.values.any { it.combat?.projectile?.missile != null || it.maintenance != null }
            ) {
                MissileTargetIndex.initial(dstMap, dstState.units.values)
            } else null
        } else {
            dstState.spatialIndex.relocate(unit)
            for (c in children) {
                dstState.spatialIndex.relocate(c)
            }
            if (hasBuildingMoved) {
                dstState.buildingTerrain = BuildingTerrain.fromLive(
                    dstMap,
                    PlayableZoneRuntime.activeUnitsForBuildingTerrain(dstMap, dstState.units),
                    dstState.buildingTerrain,
                )
            }
            dstState.missileTargets = dstState.missileTargets?.let { MissileTargetIndex.initial(dstMap, dstState.units.values) }
        }

        // Register spatial hysteresis deadzone protection on the target region (if any).
        val deadzonePx = deadzoneTiles.coerceAtLeast(0.0) * dstMap.tileWidth.toDouble()
        if (dstObj != null && !dstObj.name.isNullOrBlank()) {
            val lock = HysteresisLock(
                regionKey = regionKey(targetWorldId, dstObj.name),
                worldId = targetWorldId,
                shape = dstObj.shape,
                deadzonePx = deadzonePx,
                landedAtStep = currentStep,
            )
            registerLock(state, unit.unitId, lock)
            for (p in passengers) {
                registerLock(state, p.unitId, lock)
            }
        }
        return true
    }

    private fun registerLock(state: StepState, unitId: String, lock: HysteresisLock) {
        val map = state.transferHysteresisLocks.getOrPut(unitId) { linkedMapOf() }
        map[lock.regionKey] = lock
    }

    private fun scrubTransferredEntity(unit: MutableUnit, targetWorldId: String, position: Position) {
        unit.worldId = targetWorldId
        unit.position = position
        unit.speed = 0.0
        unit.angularVelocity = 0.0
        unit.nav = UnitNavigationState.EMPTY
        unit.movementState = com.rustedwarfare.reforge.core.sim.MovementState.IDLE
        unit.taskQueue = UnitTaskQueue()
        unit.attackCommand = null
        unit.sharedWeaponTargetId = null
        unit.tacticalCombatTargetId = null
        unit.combat?.targetId = null
        unit.namedWeaponSlots?.forEach { it.targetId = null }
        unit.factoryExitPhasing = false
        unit.centrifugalEjecting = false
        unit.lastAttackPathAttemptStep = null
    }

    private fun clearUnitActiveBeams(state: StepState, unitId: String) {
        val beamTable = state.activeBeamsBySource.remove(unitId) ?: return
        state.slots.setBeams(state.units[unitId], null)
        state.slots.recycleBeamTable(beamTable)
    }

    private fun retireBeamProjectilesFrom(state: StepState, departedIds: Set<String>) {
        if (state.projectiles.isEmpty()) return
        var removedAny = false
        for (i in state.projectiles.indices) {
            val p = state.projectiles[i]
            if (p.beam && p.alive && p.sourceUnitId in departedIds) {
                p.alive = false
                removedAny = true
            }
        }
        if (removedAny) {
            var write = 0
            for (read in state.projectiles.indices) {
                val p = state.projectiles[read]
                if (p.alive) {
                    if (write != read) state.projectiles[write] = p
                    write++
                }
            }
            if (write < state.projectiles.size) {
                state.projectiles.subList(write, state.projectiles.size).clear()
                state.interceptableDirty = true
            }
        }
    }

    private fun scrubForeignCombatReferences(srcState: StepState, departedIds: Set<String>) {
        for (other in srcState.units.values) {
            if (other.attackCommand?.targetUnitId in departedIds) {
                other.attackCommand = null
            }
            if (other.sharedWeaponTargetId in departedIds) {
                other.sharedWeaponTargetId = null
            }
            if (other.tacticalCombatTargetId in departedIds) {
                other.tacticalCombatTargetId = null
            }
            other.combat?.let { if (it.targetId in departedIds) it.targetId = null }
            other.namedWeaponSlots?.forEach { if (it.targetId in departedIds) it.targetId = null }
        }
    }

    private fun insertOrderedByUpdateKey(units: MutableMap<String, MutableUnit>, unit: MutableUnit) {
        units[unit.unitId] = unit
        if (units.size <= 1) return
        // Fast check: if already strictly sorted, avoid re-allocating.
        var prevKey: String? = null
        var sorted = true
        for (u in units.values) {
            if (prevKey != null && prevKey >= u.updateKey) {
                sorted = false
                break
            }
            prevKey = u.updateKey
        }
        if (sorted) return
        val ordered = units.values.sortedBy { it.updateKey }
        units.clear()
        for (u in ordered) {
            units[u.unitId] = u
        }
    }

    private fun isEligiblePrimaryTransferUnit(unit: MutableUnit): Boolean =
        unit.alive && !unit.reclaimed && !unit.deathPending && unit.carriedBy == null && unit.attachment == null

    internal fun computeDesiredLandingPosition(
        sourcePos: Position,
        sourceShape: MapObjectShape?,
        targetShape: MapObjectShape?,
        targetPoint: Position?,
    ): Position? {
        if (sourceShape is MapObjectShape.Rect && targetShape is MapObjectShape.Rect) {
            val u = ((sourcePos.x - sourceShape.x) / sourceShape.width).coerceIn(0.0, 1.0)
            val v = ((sourcePos.y - sourceShape.y) / sourceShape.height).coerceIn(0.0, 1.0)
            return Position(
                targetShape.x + u * targetShape.width,
                targetShape.y + v * targetShape.height,
            )
        }
        if (targetShape != null) return shapeAnchor(targetShape)
        return targetPoint
    }

    internal fun shapeAnchor(shape: MapObjectShape): Position {
        val c = shape.center()
        return Position(c.x, c.y)
    }

    internal fun isInsideExpandedEnvelope(shape: MapObjectShape, deadzonePx: Double, px: Double, py: Double): Boolean {
        val d = deadzonePx.coerceAtLeast(0.0)
        return when (shape) {
            is MapObjectShape.Rect ->
                px >= shape.x - d && px <= shape.x + shape.width + d &&
                    py >= shape.y - d && py <= shape.y + shape.height + d
            is MapObjectShape.Circle -> {
                val dx = px - shape.x
                val dy = py - shape.y
                val r = shape.radius + d
                dx * dx + dy * dy <= r * r
            }
            is MapObjectShape.Ellipse ->
                MapObjectShape.Ellipse(shape.x, shape.y, shape.radiusX + d, shape.radiusY + d)
                    .containsPoint(px, py)
            is MapObjectShape.Point -> {
                val dx = px - shape.x
                val dy = py - shape.y
                dx * dx + dy * dy <= d * d
            }
            is MapObjectShape.Polygon ->
                shape.containsPoint(px, py) ||
                    (d > 0.0 && minDistSqToSegments(px, py, shape.points, closed = true) <= d * d)
            is MapObjectShape.Polyline ->
                minDistSqToSegments(px, py, shape.points, closed = false) <= d * d
        }
    }

    private fun minDistSqToSegments(
        px: Double,
        py: Double,
        vertices: List<MapObjectVertex>,
        closed: Boolean,
    ): Double {
        if (vertices.isEmpty()) return Double.POSITIVE_INFINITY
        if (vertices.size == 1) {
            val dx = px - vertices[0].x
            val dy = py - vertices[0].y
            return dx * dx + dy * dy
        }
        var best = Double.POSITIVE_INFINITY
        val edgeCount = if (closed) vertices.size else vertices.size - 1
        for (i in 0 until edgeCount) {
            val a = vertices[i]
            val b = vertices[(i + 1) % vertices.size]
            val abx = b.x - a.x
            val aby = b.y - a.y
            val lenSq = abx * abx + aby * aby
            val t = if (lenSq <= 1e-12) 0.0 else (((px - a.x) * abx + (py - a.y) * aby) / lenSq).coerceIn(0.0, 1.0)
            val cx = a.x + t * abx
            val cy = a.y + t * aby
            val dx = px - cx
            val dy = py - cy
            val distSq = dx * dx + dy * dy
            if (distSq < best) best = distSq
        }
        return best
    }

    private fun findLegalLandingPosition(
        unit: MutableUnit,
        srcUnits: Map<String, MutableUnit>,
        desired: Position,
        dstMap: MapDefinition,
        dstState: StepState,
        targetShape: MapObjectShape?,
        sameWorld: Boolean,
    ): Position? {
        val ignoredIds: Set<String> = if (sameWorld) {
            HashSet<String>(1 + unit.attachmentIds.size).also { set ->
                set.add(unit.unitId)
                set.addAll(unit.attachmentIds.values)
            }
        } else {
            emptySet()
        }
        val ownBuilding = if (sameWorld) unit.definition.building else null
        val ownBuildingCells: Set<Pair<Int, Int>> = if (ownBuilding != null) {
            try {
                BuildingTerrain.footprint(dstMap, unit.position, ownBuilding.footprint, ownBuilding.anchor)
            } catch (_: BuildingInitializationException) {
                emptySet()
            }
        } else emptySet()
        val effectiveOccupiedBuildings: Set<Pair<Int, Int>> = if (ownBuildingCells.isEmpty()) {
            dstState.buildingTerrain?.cells.orEmpty()
        } else {
            dstState.buildingTerrain?.cells.orEmpty() - ownBuildingCells
        }
        val collisionMap = if (ownBuildingCells.isEmpty()) {
            dstState.buildingTerrain?.collisionMap?.takeIf {
                it.playableZoneMask == dstMap.playableZoneMask &&
                    it.tileDeltaRevision == dstMap.tileDeltaRevision
            } ?: if (effectiveOccupiedBuildings.isEmpty()) {
                dstMap
            } else {
                dstMap.withDynamicObstacles(effectiveOccupiedBuildings)
            }
        } else {
            dstMap.withDynamicObstacles(effectiveOccupiedBuildings)
        }
        val unitRadius = unit.definition.movementCollision.boundingRadius.coerceAtLeast(unit.definition.radius)
        val movementType = UnitLocomotion.movement(unit).type
        val contactLayer = UnitContact.layer(unit)?.let { SpatialLayer.fromContact(it) }

        fun isWithinSearchConstraint(pos: Position): Boolean = when (targetShape) {
            is MapObjectShape.Rect -> {
                val margin = minOf(unitRadius, dstMap.tileWidth.toDouble())
                pos.x >= targetShape.x - margin && pos.x <= targetShape.x + targetShape.width + margin &&
                    pos.y >= targetShape.y - margin && pos.y <= targetShape.y + targetShape.height + margin
            }
            is MapObjectShape.Circle -> {
                val r = targetShape.radius + minOf(unitRadius, dstMap.tileWidth.toDouble())
                val dx = pos.x - targetShape.x
                val dy = pos.y - targetShape.y
                dx * dx + dy * dy <= r * r
            }
            is MapObjectShape.Ellipse, is MapObjectShape.Polygon -> {
                val b = targetShape.bounds()
                val margin = minOf(unitRadius, dstMap.tileWidth.toDouble())
                pos.x >= b.minX - margin && pos.x <= b.maxX + margin &&
                    pos.y >= b.minY - margin && pos.y <= b.maxY + margin
            }
            else -> true
        }

        fun isLegal(pos: Position): Boolean {
            if (!pos.x.isFinite() || !pos.y.isFinite()) return false
            if (!isWithinSearchConstraint(pos)) return false
            if (!MapBounds.containsHull(dstMap, pos, unit.heading, unit.definition.movementCollision)) return false
            if (!PlayableZoneRuntime.isHullPlayable(pos, unit.heading, unit.definition.movementCollision, dstMap)) return false
            if (unit.attachmentIds.isNotEmpty() &&
                !UnitAttachments.containsAdjustedSlots(srcUnits, unit, dstMap, pos)
            ) return false
            if (movementType != MovementType.AIR) {
                val foundationType = unit.definition.foundationMovementType
                if (CenterTerrain.intersects(collisionMap, pos, foundationType)) return false
                val col = MapBounds.cell(pos.x, dstMap.tileWidth, dstMap.widthTiles)
                val row = MapBounds.cell(pos.y, dstMap.tileHeight, dstMap.heightTiles)
                if (collisionMap.blockingFor(movementType).isBlocked(col, row)) return false
            }
            if (unit.definition.building != null) {
                try {
                    BuildingTerrain.placementCells(dstMap, unit.definition, pos, effectiveOccupiedBuildings)
                } catch (_: BuildingInitializationException) {
                    return false
                }
            }
            if (contactLayer != null) {
                val queryPad = unitRadius + 48.0
                val nearby = dstState.spatialIndex.queryBounds(
                    contactLayer,
                    pos.x - queryPad,
                    pos.x + queryPad,
                    pos.y - queryPad,
                    pos.y + queryPad,
                )
                for (ni in nearby.indices) {
                    val other = nearby[ni]
                    if (other.unitId in ignoredIds || !other.alive || other.carriedBy != null || other.attachment != null) {
                        continue
                    }
                    val otherR = other.definition.movementCollision.boundingRadius.coerceAtLeast(other.definition.radius)
                    val minSep = unitRadius + otherR + 1.0
                    if (hypot(pos.x - other.position.x, pos.y - other.position.y) < minSep) {
                        return false
                    }
                }
            }
            return true
        }

        if (isLegal(desired)) return desired

        val stepDist = (unitRadius * 1.15).coerceIn(RADIAL_STEP_MIN, RADIAL_STEP_MAX)
        val maxRadius = when (targetShape) {
            is MapObjectShape.Rect -> minOf(RECT_SEARCH_MAX_RADIUS, hypot(targetShape.width, targetShape.height) + unitRadius)
            is MapObjectShape.Circle -> minOf(RECT_SEARCH_MAX_RADIUS, targetShape.radius * 2.0 + unitRadius)
            else -> POINT_SEARCH_MAX_RADIUS
        }
        val maxRings = (maxRadius / stepDist).toInt().coerceAtLeast(1)
        for (ring in 1..maxRings) {
            val radius = ring * stepDist
            val samples = maxOf(8, ring * 8)
            for (k in 0 until samples) {
                val angle = (2.0 * PI * k) / samples
                val candidate = Position(desired.x + cos(angle) * radius, desired.y + sin(angle) * radius)
                if (isLegal(candidate)) return candidate
            }
        }
        return null
    }

    private fun effectiveMapForWorld(
        context: SimulationContext,
        state: StepState,
        rootScenario: Scenario,
        worldId: String,
        worldState: StepState? = null,
    ): MapDefinition {
        SubWorldStateMount.syncMounted(state)
        val slotState = worldState ?: if (state.subWorlds != null) {
            if (worldId == state.activeSubWorldId) state else state.subWorlds?.get(worldId)?.state ?: state
        } else {
            state
        }
        val viewMap = if (context.currentStepState === state) {
            context.subWorldCoordinator.scenarioViewFor(worldId).map
        } else {
            val base = rootScenario.mapForWorld(worldId)
            val withDeltas = if (!slotState.tileDeltaTable.isEmpty()) {
                base.withTileDeltas(slotState.tileDeltaTable.deltas(), slotState.tileDeltaTable.revision)
            } else {
                base
            }
            withDeltas.withPlayableZoneMask(slotState.playableZoneMask)
        }
        val effectiveMask = slotState.playableZoneMask
        return if (viewMap.playableZoneMask == effectiveMask) viewMap else viewMap.withPlayableZoneMask(effectiveMask)
    }

    private fun unitsMapForWorld(state: StepState, worldId: String): Map<String, MutableUnit>? {
        val map = state.subWorlds
        if (map == null) {
            return if (worldId == state.activeSubWorldId) state.units else null
        }
        val slot = map[worldId] ?: return null
        return if (slot.worldId == state.activeSubWorldId) state.units else slot.state.units
    }

    private fun subWorldStateMutable(
        state: StepState,
        worldId: String,
        planningRollback: PathSearchRollback,
    ): StepState {
        val map = state.subWorlds ?: return state
        val slot = checkNotNull(map[worldId]) { "Unknown sub-world '$worldId'" }
        val wasShared = slot.sharedDormant
        val inner = slot.ensureMutable(planningRollback)
        if (state.activeSubWorldId == worldId) {
            if (wasShared) {
                SubWorldStateMount.mountInto(state, slot)
            } else {
                SubWorldStateMount.syncFrom(state, slot)
            }
        }
        return inner
    }
}

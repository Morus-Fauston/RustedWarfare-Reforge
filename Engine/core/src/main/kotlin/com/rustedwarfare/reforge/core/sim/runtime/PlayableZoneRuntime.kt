package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.PlayableZoneMask
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.PlayableZoneObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.Transport

internal data class PendingZoneMutation(
    val worldId: String,
    val objectName: String,
    val unlock: Boolean,
)

/**
 * Authoritative runtime enforcement for [PlayableZoneMask] (`ADR-031 §2` / `ENG-P039-005`):
 * - Zero-overhead O(1) fast path when `map.playableZoneMask == null || map.playableZoneMask.isFullOpen`;
 * - Dormant entity detection (including attached turret modules whose parent is dormant);
 * - Post-step hard-boundary circle clamping and wall sliding for ALL layers including `AIR`;
 * - Atomic step-end `/zone unlock | lock` settlement with full terrain, building, flow-field,
 *   knowledge, and external target-lock synchronization.
 */
internal object PlayableZoneRuntime {
    private val clampScratch = ThreadLocal.withInitial { DoubleArray(2) }

    fun toObservation(mask: PlayableZoneMask?): PlayableZoneObservation? {
        if (mask == null) return null
        return PlayableZoneObservation(
            widthTiles = mask.widthTiles,
            heightTiles = mask.heightTiles,
            activeMask = mask.copyCells(),
            activeMinCol = mask.activeMinCol,
            activeMinRow = mask.activeMinRow,
            activeMaxCol = mask.activeMaxCol,
            activeMaxRow = mask.activeMaxRow,
            revision = mask.revision,
            isFullOpen = mask.isFullOpen,
        )
    }

    /**
     * Returns `true` iff [unit] is currently inside a non-playable/locked zone cell (or is an
     * attached child whose parent unit is dormant). Standard full-open maps short-circuit in O(1).
     */
    fun isUnitDormant(
        unit: MutableUnit,
        units: Map<String, MutableUnit>,
        map: MapDefinition,
    ): Boolean = isUnitDormant(unit, units, map.playableZoneMask, map.tileWidth, map.tileHeight)

    fun isUnitDormant(
        unit: MutableUnit,
        units: Map<String, MutableUnit>,
        mask: PlayableZoneMask?,
        tileWidth: Int,
        tileHeight: Int,
    ): Boolean {
        if (mask == null || mask.isFullOpen) return false
        val attachment = unit.attachment
        if (attachment != null) {
            val parent = units[attachment.parentId]
            if (parent != null) {
                return !mask.isPlayableWorldPoint(parent.position.x, parent.position.y, tileWidth, tileHeight)
             }
        }
        val carriedBy = unit.carriedBy
        if (carriedBy != null) {
            val carrier = units[carriedBy]
            if (carrier != null) {
                return !mask.isPlayableWorldPoint(carrier.position.x, carrier.position.y, tileWidth, tileHeight)
            }
        }
        return !mask.isPlayableWorldPoint(unit.position.x, unit.position.y, tileWidth, tileHeight)
    }

    fun isUnitDormant(unit: MutableUnit, map: MapDefinition): Boolean {
        val mask = map.playableZoneMask ?: return false
        if (mask.isFullOpen) return false
        return !mask.isPlayableWorldPoint(unit.position.x, unit.position.y, map.tileWidth, map.tileHeight)
    }

    fun isObservationUnitDormant(
        unit: UnitObservation,
        byId: Map<String, UnitObservation>,
        map: MapDefinition,
    ): Boolean {
        val mask = map.playableZoneMask ?: return false
        if (mask.isFullOpen) return false
        val parentId = unit.attachment?.parentUnitId
        if (parentId != null) {
            val parent = byId[parentId]
            if (parent != null) {
                return !mask.isPlayableWorldPoint(parent.position.x, parent.position.y, map.tileWidth, map.tileHeight)
            }
        }
        return !mask.isPlayableWorldPoint(unit.position.x, unit.position.y, map.tileWidth, map.tileHeight)
    }

    fun isPositionPlayable(position: Position, map: MapDefinition): Boolean {
        val mask = map.playableZoneMask ?: return true
        if (mask.isFullOpen) return true
        return mask.isPlayableWorldPoint(position.x, position.y, map.tileWidth, map.tileHeight)
    }

    fun isCellPlayable(col: Int, row: Int, map: MapDefinition): Boolean {
        val mask = map.playableZoneMask ?: return true
        if (mask.isFullOpen) return true
        return mask.isPlayableCell(col, row)
    }

    fun activeUnitsForBuildingTerrain(
        map: MapDefinition,
        units: Map<String, MutableUnit>,
    ): Collection<MutableUnit> {
        val mask = map.playableZoneMask
        if (mask == null || mask.isFullOpen) return units.values
        return units.values.filter { !isUnitDormant(it, units, map) }
    }

    fun isCirclePlayable(position: Position, radius: Double, map: MapDefinition): Boolean {
        val mask = map.playableZoneMask ?: return true
        if (mask.isFullOpen) return true
        return mask.isCircleInsidePlayable(position.x, position.y, radius, map.tileWidth, map.tileHeight)
    }

    fun isHullPlayable(
        position: Position,
        heading: Double,
        shape: com.rustedwarfare.reforge.core.content.MovementCollisionShape,
        map: MapDefinition,
    ): Boolean {
        val mask = map.playableZoneMask ?: return true
        if (mask.isFullOpen) return true
        return mask.isHullInsidePlayable(position.x, position.y, heading, shape, map.tileWidth, map.tileHeight)
    }

    fun effectiveBoundaryRadius(unit: MutableUnit): Double {
        val mvType = UnitLocomotion.movement(unit).type
        val base = maxOf(Transport.boundaryRadius(unit), unit.definition.radius)
        return if (mvType == MovementType.AIR) {
            maxOf(base, unit.definition.movementCollision.boundingRadius)
        } else {
            base
        }
    }

    /**
     * Enforces strict hard-wall containment after movement and separation so that neither centroid
     * nor collision disk of any active unit (including `MovementType.AIR`) crosses into a
     * non-playable cell on any tick.
     */
    fun enforceHardBoundary(
        unit: MutableUnit,
        map: MapDefinition,
        fallbackPos: Position,
        spatialIndex: WorldSpatialIndex,
    ): Boolean {
        val mask = map.playableZoneMask ?: return false
        if (mask.isFullOpen) return false
        if (!unit.alive || unit.carriedBy != null || unit.attachment != null || unit.definition.building != null) {
            return false
        }
        val radius = effectiveBoundaryRadius(unit)
        val pos = unit.position
        if (mask.isCircleInsidePlayable(pos.x, pos.y, radius, map.tileWidth, map.tileHeight)) {
            return false
        }
        val out = clampScratch.get()
        val adjusted = mask.clampCircleToPlayable(
            targetX = pos.x,
            targetY = pos.y,
            radius = radius,
            tileWidth = map.tileWidth,
            tileHeight = map.tileHeight,
            fallbackX = fallbackPos.x,
            fallbackY = fallbackPos.y,
            outXY = out,
        )
        if (!adjusted) return false
        val nextPos = Position(out[0], out[1])
        if (nextPos != pos) {
            if (unit.definition.movement.slidingMode) {
                val nx = nextPos.x - pos.x
                val ny = nextPos.y - pos.y
                val nLen = kotlin.math.hypot(nx, ny)
                if (nLen > 1e-6) {
                    val ux = nx / nLen
                    val uy = ny / nLen
                    val fv = unit.flightVelocity
                    val vn = fv.x * ux + fv.y * uy
                    if (vn < 0.0) {
                        unit.flightVelocity = Position(fv.x - vn * ux, fv.y - vn * uy)
                    }
                }
            }
            unit.position = nextPos
            spatialIndex.relocate(unit)
            return true
        }
        return false
    }

    /**
     * Advances multi-waypoint `PlayableZoneMask` corridor legs for `MovementType.AIR` units
     * without touching frozen `core.navigation`. Returns the active intermediate corridor
     * waypoint while `unit.pathPoints.size > 1`, or `null` once on the final straight leg.
     */
    fun advanceAirCorridorWaypoint(unit: MutableUnit, map: MapDefinition): Position? {
        val mask = map.playableZoneMask ?: return null
        if (mask.isFullOpen) return null
        if (UnitLocomotion.movement(unit).type != MovementType.AIR) return null
        if (unit.pathPoints.size <= 1) return null
        val r = effectiveBoundaryRadius(unit)
        val captureDist = maxOf(28.0, r * 2.0)
        val captureDistSq = captureDist * captureDist
        while (unit.pathPoints.size > 1) {
            val first = unit.pathPoints[0]
            val dx = unit.position.x - first.x
            val dy = unit.position.y - first.y
            val reached = dx * dx + dy * dy <= captureDistSq
            val canLookahead = com.rustedwarfare.reforge.core.sim.tactics.PlayableZoneAirRouter.isSegmentClear(
                unit.position,
                unit.pathPoints[1],
                r + 4.0,
                map,
                mask,
            )
            if (reached || canLookahead) {
                unit.nav = unit.nav.popFrontWaypoint(clearLocalSegment = false)
            } else {
                break
            }
        }
        return if (unit.pathPoints.size > 1) unit.pathPoints[0] else null
    }

    /**
     * Applies [mask]'s non-playable tile blocking bits onto a packed [PlayerAuthorizedTerrainMask]
     * cell value without revealing unexplored cells (`ENG-P039-005`).
     */
    fun maskTerrainCellBits(
        packed: Int,
        index: Int,
        mask: PlayableZoneMask?,
    ): Int {
        if (mask == null || mask.isFullOpen || mask.isPlayableIndex(index)) return packed
        return (packed and com.rustedwarfare.reforge.core.sim.PlayerAuthorizedTerrainMask.ALL_DYNAMIC_PASS_BITS.inv()) or
            com.rustedwarfare.reforge.core.sim.PlayerAuthorizedTerrainMask.BIT_BLOCK_BUILDINGS
    }

    fun applyMaskToTerrainArray(base: IntArray, mask: PlayableZoneMask?) {
        if (mask == null || mask.isFullOpen) return
        for (i in base.indices) {
            if (!mask.isPlayableIndex(i)) {
                base[i] = (base[i] and com.rustedwarfare.reforge.core.sim.PlayerAuthorizedTerrainMask.ALL_DYNAMIC_PASS_BITS.inv()) or
                    com.rustedwarfare.reforge.core.sim.PlayerAuthorizedTerrainMask.BIT_BLOCK_BUILDINGS
            }
        }
    }

    /**
     * Atomically settles all queued `/zone unlock` and `/zone lock` mutations at step end.
     * Returns the set of affected sub-world IDs whose terrain, vision, and buildings must be re-staged.
     */
    fun settlePendingMutations(
        context: SimulationContext,
        state: StepState,
        rootScenario: Scenario,
    ): Set<String> {
        if (state.pendingZoneMutations.isEmpty()) return emptySet()
        SubWorldStateMount.syncMounted(state)
        val batch = ArrayList(state.pendingZoneMutations)
        state.pendingZoneMutations.clear()

        val affectedWorlds = LinkedHashSet<String>()
        val lockedWorldIds = LinkedHashSet<String>()
        for (i in batch.indices) {
            val mut = batch[i]
            val sw = rootScenario.subWorld(mut.worldId) ?: continue
            val obj = sw.map.findMapObjectByName(mut.objectName) ?: continue
            if (!PlayableZoneMask.isSupportedZoneShape(obj.shape)) continue

            context.subWorldCoordinator.withMountedSubWorld(mut.worldId) {
                context.subWorldCoordinator.ensureSlotMutableAndMounted(mut.worldId, wake = mut.unlock)
                val baseMap = sw.map
                val currentMask = state.playableZoneMask
                    ?: baseMap.playableZoneMask
                    ?: PlayableZoneMask.fullOpen(baseMap.widthTiles, baseMap.heightTiles, revision = 0L)
                val regionCells = PlayableZoneMask.rasterizeShape(
                    shape = obj.shape,
                    widthTiles = baseMap.widthTiles,
                    heightTiles = baseMap.heightTiles,
                    tileWidth = baseMap.tileWidth,
                    tileHeight = baseMap.tileHeight,
                )
                val nextMask = if (mut.unlock) currentMask.union(regionCells) else currentMask.subtract(regionCells)
                state.playableZoneMask = nextMask
                val updatedScenario = context.subWorldCoordinator.updateSubWorldPlayableZoneMask(mut.worldId, nextMask)
                val updatedMap = updatedScenario.map

                // Invalidate terrain, flow-field, building terrain, and player terrain knowledge blocking caches.
                state.terrainSpace = AuthorizedTerrainSpace()
                state.flowFields = state.flowFields.resetForWorld(context.activeCandidateRollback).also {
                    it.flowCostModulator = context.flowCostModulator
                }
                state.buildingTerrain = BuildingTerrain.fromLive(
                    updatedMap,
                    activeUnitsForBuildingTerrain(updatedMap, state.units),
                    old = null,
                )
                state.knowledgeStores?.let { stores ->
                    val refreshed = LinkedHashMap<String, com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge>(stores.size * 2)
                    for ((pid, store) in stores) {
                        refreshed[pid] = store.resyncStaticTerrainBlocking(
                            context.world,
                            updatedMap.blocking,
                            updatedMap.staticLayerBlockMasks,
                        )
                    }
                    state.knowledgeStores = refreshed
                }
                // Force automatic vision recomputation so newly awakened/locked units update visibility on this exact tick.
                state.automaticVisionState = null

                if (!mut.unlock) {
                    lockedWorldIds.add(mut.worldId)
                    freezeNewlyDormantUnitsAndSeverLocks(context, state, updatedScenario)
                }
                state.pendingEvents += Event(
                    if (mut.unlock) "zone-unlocked" else "zone-locked",
                    "${mut.worldId}:${mut.objectName}",
                )
                SubWorldStateMount.syncMounted(state)
                affectedWorlds.add(mut.worldId)
            }
        }
        return affectedWorlds
    }

    private fun freezeNewlyDormantUnitsAndSeverLocks(
        context: SimulationContext,
        state: StepState,
        scenario: Scenario,
    ) {
        val map = scenario.map
        val dormantIds = HashSet<String>()
        for (unit in state.units.values) {
            if (!unit.alive) continue
            if (isUnitDormant(unit, state.units, map)) {
                dormantIds.add(unit.unitId)
                state.movePlanning.cancel(unit.unitId)
                state.pendingFlowStart.remove(unit.unitId)
                unit.cancelRoute(clearRequested = true)
                unit.attackCommand = null
                unit.tacticalCombatTargetId = null
                unit.bomberApproach = null
                unit.clearWeaponTargets()
                unit.taskQueue = UnitTaskQueue()
            }
        }
        // Cancel any blueprints whose footprint now intersects a locked non-playable tile.
        if (!state.blueprintPool.isEmpty()) {
            for (player in scenario.players) {
                val owner = player.playerId
                val owned = state.blueprintPool.forOwner(owner)
                if (owned.isEmpty()) continue
                var invalidIds: MutableSet<String>? = null
                for (i in 0 until owned.size) {
                    val bp = owned[i]
                    val def = scenario.unitDefinitions[bp.rootTypeId] ?: scenario.unitDefinitions[bp.desiredTypeId]
                    val cells = if (def != null) {
                        com.rustedwarfare.reforge.core.sim.ConstructionBlueprintPool.footprintCells(map, bp.position, def)
                    } else {
                        emptyList()
                    }
                    val outside = !isPositionPlayable(bp.position, map) ||
                        cells.any { !isCellPlayable(it.first, it.second, map) }
                    if (outside) {
                        val set = invalidIds ?: LinkedHashSet<String>().also { invalidIds = it }
                        set.add(bp.blueprintId)
                    }
                }
                val toRemove = invalidIds ?: continue
                val (nextPool, removed) = state.blueprintPool.removeByIds(owner, toRemove)
                state.blueprintPool = nextPool
                if (removed.isNotEmpty()) {
                    context.fogBridgeHandle.clearBuilderBlueprintTasks(state, owner, toRemove)
                    for (bp in removed) {
                        state.pendingEvents += Event("blueprint-cancelled", bp.blueprintId)
                    }
                }
            }
        }
        // Always sanitize active units: sever locks on newly dormant units AND cancel active/queued
        // orders pointing into newly locked coordinates even when no units stood in the locked region.
        for (unit in state.units.values) {
            if (!unit.alive || unit.unitId in dormantIds) continue
            if (dormantIds.isNotEmpty()) {
                if (unit.attackCommand?.targetUnitId in dormantIds) unit.attackCommand = null
                if (unit.tacticalCombatTargetId in dormantIds) unit.tacticalCombatTargetId = null
                if (unit.primaryCombatTargetId in dormantIds) unit.clearWeaponTargets()
            }
            if (unit.factoryRally?.let { !isPositionPlayable(it, map) } == true) {
                unit.factoryRally = null
            }
            val tasks = unit.tasks
            if (tasks.isNotEmpty()) {
                var removedAny = false
                var headRemoved = false
                for (i in 0 until tasks.size) {
                    val task = tasks[i]
                    val badTargetUnit = dormantIds.isNotEmpty() && task.targetUnitId != null && task.targetUnitId in dormantIds
                    val badTargetPos = task.target != null && !isPositionPlayable(task.target, map)
                    if (badTargetUnit || badTargetPos) {
                        removedAny = true
                        if (i == 0) headRemoved = true
                    }
                }
                if (removedAny) {
                    var rebuilt = UnitTaskQueue()
                    for (i in 0 until tasks.size) {
                        val task = tasks[i]
                        val badTargetUnit = dormantIds.isNotEmpty() && task.targetUnitId != null && task.targetUnitId in dormantIds
                        val badTargetPos = task.target != null && !isPositionPlayable(task.target, map)
                        if (!badTargetUnit && !badTargetPos) rebuilt = rebuilt.append(task)
                    }
                    unit.taskQueue = rebuilt
                    if (headRemoved) {
                        state.movePlanning.cancel(unit.unitId)
                        state.pendingFlowStart.remove(unit.unitId)
                        unit.cancelRoute(clearRequested = true)
                        unit.constructionElapsed = 0f
                        unit.constructionWorking = false
                    }
                }
            }
            val mvTarget = unit.moveTarget
            if (mvTarget != null && !isPositionPlayable(mvTarget, map)) {
                state.movePlanning.cancel(unit.unitId)
                state.pendingFlowStart.remove(unit.unitId)
                unit.cancelRoute(clearRequested = true)
            }
        }
    }
}

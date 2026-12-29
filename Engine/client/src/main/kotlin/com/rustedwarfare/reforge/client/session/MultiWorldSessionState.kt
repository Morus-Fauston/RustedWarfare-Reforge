package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.sim.OwnedUnitWorldLocator
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.StageDirectory
import com.rustedwarfare.reforge.core.sim.observeStages
import java.util.Collections

/**
 * Result of resolving the majority sub-world for a cross-world `1..0` control-group chase (`ENG-P039-004`).
 */
internal data class RemoteGroupChaseTarget(
    val worldId: String,
    val memberCount: Int,
    val focusPosition: Position,
)

/**
 * Cohesive per-session multi-world state owning `activeWorldId`, per-sub-world saved camera memory,
 * fog-safe own-unit presence across sub-worlds (`ADR-015`), and deterministic majority-world chase
 * resolution (`ENG-P039-004`). Keeps [SandboxSession] well below the 950-line guard.
 */
internal class MultiWorldSessionState(private val scenario: Scenario) {
    private val effectiveWorlds = scenario.effectiveSubWorlds()

    var worldOrder: List<String> = Collections.unmodifiableList(effectiveWorlds.filter { it.initiallySelectable }.map { it.worldId })
        private set
    val isMultiWorld: Boolean get() = worldOrder.size > 1
    private var labelsById: Map<String, String> = effectiveWorlds.filter { it.initiallySelectable }.associate { sw ->
        sw.worldId to (sw.displayName?.takeIf { it.isNotBlank() } ?: sw.worldId)
    }

    var activeWorldId: String = scenario.defaultWorldId.takeIf { it in worldOrder } ?: worldOrder.first()
        private set

    var activeWorldRevision: Long = 0L
        private set

    var ownUnitsPresenceRevision: Long = 0L
        private set

    private val savedCameras = LinkedHashMap<String, MapCamera>(effectiveWorlds.size * 2)
    private var ownUnitsAcrossWorlds: Map<String, OwnedUnitWorldLocator> = emptyMap()
    private val worldsWithOwnAliveUnits = LinkedHashSet<String>()

    private var directory: StageDirectory? = null

    fun updateDirectory(next: StageDirectory) {
        if (next == directory) return
        val before = directory
        directory = next
        labelsById = next.choices.associate { it.worldId to (it.label?.takeIf(String::isNotBlank) ?: it.worldId) }
        worldOrder = Collections.unmodifiableList(labelsById.keys.toList())
        savedCameras.keys.removeAll(next.destroyed)
        if (activeWorldId !in labelsById) {
            switchActiveWorld(next.fallback ?: worldOrder.first())
        } else if (before != null) {
            activeWorldRevision++
        }
    }

    fun worldLabel(worldId: String): String = labelsById[worldId] ?: worldId

    fun activeMap(): MapDefinition = scenario.mapForWorld(activeWorldId)

    fun saveCamera(worldId: String, camera: MapCamera) {
        if (worldId in labelsById) {
            savedCameras[worldId] = camera
        }
    }

    fun savedCamera(worldId: String): MapCamera? = savedCameras[worldId]

    fun snapshotSavedCameras(): Map<String, MapCamera> =
        Collections.unmodifiableMap(LinkedHashMap(savedCameras))

    fun restoreSavedState(targetWorldId: String, cameras: Map<String, MapCamera>) {
        savedCameras.clear()
        for ((wid, cam) in cameras) {
            if (wid in labelsById) savedCameras[wid] = cam
        }
        if (targetWorldId in labelsById && activeWorldId != targetWorldId) {
            activeWorldId = targetWorldId
            activeWorldRevision++
        }
    }

    fun switchActiveWorld(targetWorldId: String): Boolean {
        if (targetWorldId !in labelsById) return false
        if (activeWorldId == targetWorldId) return false
        activeWorldId = targetWorldId
        activeWorldRevision++
        return true
    }

    fun nextWorldId(delta: Int): String? {
        if (!isMultiWorld || worldOrder.isEmpty()) return null
        val curIdx = worldOrder.indexOf(activeWorldId).coerceAtLeast(0)
        val step = if (delta >= 0) 1 else -1
        val nextIdx = (curIdx + step + worldOrder.size) % worldOrder.size
        return worldOrder[nextIdx]
    }

    fun refreshOwnUnitsAcrossWorlds(locators: Map<String, OwnedUnitWorldLocator>) {
        ownUnitsAcrossWorlds = locators
        val prevCount = worldsWithOwnAliveUnits.size
        val nextSet = LinkedHashSet<String>(worldOrder.size * 2)
        for (loc in locators.values) {
            nextSet.add(loc.worldId)
        }
        if (nextSet.size != prevCount || nextSet != worldsWithOwnAliveUnits) {
            worldsWithOwnAliveUnits.clear()
            worldsWithOwnAliveUnits.addAll(nextSet)
            ownUnitsPresenceRevision++
        }
    }

    fun allOwnUnitsAcrossWorlds(): Map<String, OwnedUnitWorldLocator> = ownUnitsAcrossWorlds

    fun hasOwnAliveUnitsIn(worldId: String): Boolean = worldId in worldsWithOwnAliveUnits

    fun resolveRemoteGroupChase(memberIds: Collection<String>, excludeWorldId: String): RemoteGroupChaseTarget? {
        if (!isMultiWorld || memberIds.isEmpty()) return null
        val counts = LinkedHashMap<String, Int>()
        val sumX = LinkedHashMap<String, Double>()
        val sumY = LinkedHashMap<String, Double>()
        for (id in memberIds) {
            val loc = ownUnitsAcrossWorlds[id] ?: continue
            if (loc.worldId == excludeWorldId) continue
            counts[loc.worldId] = (counts[loc.worldId] ?: 0) + 1
            sumX[loc.worldId] = (sumX[loc.worldId] ?: 0.0) + loc.position.x
            sumY[loc.worldId] = (sumY[loc.worldId] ?: 0.0) + loc.position.y
        }
        if (counts.isEmpty()) return null
        var bestWorldId: String? = null
        var bestCount = -1
        for (wid in worldOrder) {
            val c = counts[wid] ?: continue
            if (c > bestCount) {
                bestCount = c
                bestWorldId = wid
            }
        }
        val targetWid = bestWorldId ?: return null
        val cx = (sumX[targetWid] ?: 0.0) / bestCount.toDouble()
        val cy = (sumY[targetWid] ?: 0.0) / bestCount.toDouble()
        return RemoteGroupChaseTarget(targetWid, bestCount, Position(cx, cy))
    }

    fun initialFocusPosition(
        worldId: String,
        observation: PlayerObservation,
        localPlayerId: String,
        isAllAiSpectator: Boolean,
        spectatorViewPlayerId: String?,
        isBuilding: (String) -> Boolean,
    ): Position {
        val focusOwner = if (isAllAiSpectator) spectatorViewPlayerId else localPlayerId
        val candidates = observation.units.filter {
            it.alive && (focusOwner == null || it.ownerPlayerId == focusOwner) &&
                it.carriedBy == null && it.attachment == null
        }.ifEmpty {
            if (isAllAiSpectator) {
                observation.units.filter { it.alive && it.carriedBy == null && it.attachment == null }
            } else {
                emptyList()
            }
        }
        if (candidates.isNotEmpty()) {
            candidates.firstOrNull {
                it.typeId == "commandCenter" || it.typeId.contains("commandCenter", ignoreCase = true)
            }?.let { return it.position }
            candidates.firstOrNull {
                scenario.unitDefinitions[it.typeId]?.production != null && isBuilding(it.typeId)
            }?.let { return it.position }
            candidates.firstOrNull {
                scenario.unitDefinitions[it.typeId]?.builder != null && !isBuilding(it.typeId)
            }?.let { return it.position }
            candidates.firstOrNull { isBuilding(it.typeId) }?.let { return it.position }
            return candidates.first().position
        }
        val map = scenario.mapForWorld(worldId)
        return Position(
            map.widthTiles.toDouble() * map.tileWidth * 0.5,
            map.heightTiles.toDouble() * map.tileHeight * 0.5,
        )
    }

    fun clear() {
        savedCameras.clear()
        ownUnitsAcrossWorlds = emptyMap()
        worldsWithOwnAliveUnits.clear()
    }
}

internal fun SandboxSession.subWorldLabel(worldId: String): String = multiWorldState.worldLabel(worldId)

internal fun SandboxSession.subWorldHasOwnAliveUnits(worldId: String): Boolean =
    isOpen && isMultiWorld && !isAllAiSpectator && multiWorldState.hasOwnAliveUnitsIn(worldId)

internal fun SandboxSession.groupHasOffWorldMembers(index: Int): Boolean =
    selectionControllerForExtensions.groupHasOffWorldMembers(index)

internal fun SandboxSession.switchActiveWorld(targetWorldId: String, focusPosition: Position? = null): Boolean {
    val prev = multiWorldState.activeWorldId
    if (!isOpen || !multiWorldState.switchActiveWorld(targetWorldId)) return false
    refreshFrameAfterWorldSwitch()
    onActiveWorldChanged?.invoke(prev, targetWorldId, focusPosition)
    return true
}

internal fun SandboxSession.cycleActiveWorld(delta: Int): Boolean {
    val next = multiWorldState.nextWorldId(delta) ?: return false
    return switchActiveWorld(next)
}

internal fun SandboxSession.saveCameraForActiveWorld(camera: MapCamera) =
    multiWorldState.saveCamera(activeWorldId, camera)

internal fun SandboxSession.savedCameraForWorld(worldId: String): MapCamera? =
    multiWorldState.savedCamera(worldId)

internal fun SandboxSession.snapshotWorldCameras(): Map<String, MapCamera> =
    multiWorldState.snapshotSavedCameras()

internal fun SandboxSession.restoreMultiWorldView(
    targetWorldId: String,
    cameras: Map<String, MapCamera>,
) {
    multiWorldState.restoreSavedState(targetWorldId, cameras)
    refreshFrameAfterWorldSwitch()
}

internal fun SandboxSession.initialFocusForActiveWorld(): Position = multiWorldState.initialFocusPosition(
    activeWorldId, observation, localPlayerId, isAllAiSpectator, spectatorViewPlayerId, ::isBuilding,
)

internal object MultiWorldSessionHelpers {
    fun stockpileCapacity(scenario: Scenario, typeId: String): Int? {
        val def = scenario.unitDefinitions[typeId] ?: return null
        def.nuclearSilo?.kind?.let { kind ->
            return when (kind) {
                com.rustedwarfare.reforge.core.content.NuclearSiloKind.LAUNCHER -> 4
                com.rustedwarfare.reforge.core.content.NuclearSiloKind.INTERCEPTOR -> 12
            }
        }
        def.customActions?.actions?.firstOrNull { it.ammoProduction != null }?.ammoProduction?.let {
            return it.queueLimit
        }
        if (def.attachmentModule?.interception != null) return 12
        return null
    }

    fun siteConstructionPrice(scenario: Scenario, typeId: String): Long? {
        val def = scenario.unitDefinitions[typeId] ?: return null
        return def.siteConstruction?.price
            ?: def.construction?.price
            ?: def.build?.price
            ?: scenario.maintenanceContract?.basePrices?.get(typeId)
    }

    fun bunkerDeployedState(scenario: Scenario, typeId: String): Boolean? {
        val actions = scenario.unitDefinitions[typeId]?.customActions?.actions ?: return null
        if (actions.any { it.name == "undeploy" && it.visible }) return true
        if (actions.any { it.name == "deploy" && it.visible }) return false
        return null
    }

    fun nautilusSurfaceState(scenario: Scenario, typeId: String): Boolean? {
        val actions = scenario.unitDefinitions[typeId]?.customActions?.actions ?: return null
        if (typeId.startsWith("nautilusSubmarine")) {
            if (actions.any { it.name == "dive" && it.visible }) return true
            if (actions.any { it.name == "surface" && it.visible }) return false
        }
        return null
    }
}

internal fun SandboxSession.syncStageDirectory() {
    if (!scenario.isMultiWorld) return
    val viewer = when {
        isAllAiSpectator -> spectatorViewPlayerId
        isPostMatchFullMapReplay -> null
        else -> localPlayerId
    }
    val context = commandContextInternal
    multiWorldState.updateDirectory(context.observeStages(context.world, viewer, activeWorldId))
}

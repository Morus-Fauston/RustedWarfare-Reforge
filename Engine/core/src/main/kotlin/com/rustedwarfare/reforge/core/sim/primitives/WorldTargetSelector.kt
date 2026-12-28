package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.runtime.hasTag
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.PlayableZoneRuntime
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount

internal data class ResolvedMapObject(
    val worldId: String,
    val map: MapDefinition,
    val definition: MapObjectDefinition,
)

internal sealed interface MapObjectResolveResult {
    data class Found(val resolved: ResolvedMapObject) : MapObjectResolveResult
    data class Error(val code: String) : MapObjectResolveResult
}

internal data class SelectedEntity(
    val worldId: String,
    val unit: MutableUnit,
)

internal sealed interface SelectorResolveResult {
    data class Matched(val entities: List<SelectedEntity>) : SelectorResolveResult
    data class Error(val code: String) : SelectorResolveResult
}

/**
 * Deterministic `@[worldId:]objectName` resolver and `@e[...]` target selector (`ADR-031` / `ENG-P040-001`).
 *
 * Uses sub-world `WorldSpatialIndex` AABB coarse filtering followed by pure-rational
 * `MapObjectShape.containsPoint`, excludes dormant/dead/carried/attached entities, and sorts
 * deterministically with stable tie-breakers (`objectId`, `updateKey`, `unitId`).
 */
internal object WorldTargetSelector {
    fun resolveMapObject(
        rootScenario: Scenario,
        ref: MapObjectRef,
        defaultWorldId: String,
    ): MapObjectResolveResult {
        val wid = ref.worldId ?: defaultWorldId
        val subWorld = rootScenario.subWorld(wid) ?: return MapObjectResolveResult.Error("unknown-sub-world")
        val obj = subWorld.map.findMapObjectByName(ref.objectName)
            ?: return MapObjectResolveResult.Error("unknown-object")
        return MapObjectResolveResult.Found(ResolvedMapObject(wid, subWorld.map, obj))
    }

    fun resolveTargetSpec(
        state: StepState,
        rootScenario: Scenario,
        spec: TargetSpec,
        defaultWorldId: String,
        randomSource: SelectorRandomSource? = null,
    ): SelectorResolveResult = when (spec) {
        is TargetSpec.Selector -> select(state, rootScenario, spec.selector, defaultWorldId, randomSource)
        is TargetSpec.UnitId -> {
            val wid = SubWorldStateMount.findUnitWorldId(state, spec.unitId)
            val u = SubWorldStateMount.findUnit(state, spec.unitId)
            if (wid == null || u == null || state.subWorlds?.get(wid)?.frozen == true) {
                SelectorResolveResult.Matched(emptyList())
            } else {
                val swMap = rootScenario.mapForWorld(wid)
                val swUnits = subWorldState(state, wid)?.units ?: state.units
                if (isSelectable(u, swUnits, swMap)) {
                    SelectorResolveResult.Matched(listOf(SelectedEntity(wid, u)))
                } else {
                    SelectorResolveResult.Matched(emptyList())
                }
            }
        }
    }

    fun select(
        state: StepState,
        rootScenario: Scenario,
        selector: EntitySelector,
        defaultWorldId: String,
        randomSource: SelectorRandomSource? = null,
    ): SelectorResolveResult {
        if (selector.limit != null && selector.limit <= 0) {
            return SelectorResolveResult.Error("invalid-limit")
        }
        val normalizedOwner = selector.owner?.let(NeutralSeats::normalizeOwnerId)
        if (selector.teamTag != null && selector.teamTag !in state.modBus?.teamTags?.get(normalizedOwner).orEmpty()) {
            return SelectorResolveResult.Matched(emptyList())
        }
        val resolvedRegion: ResolvedMapObject? = if (selector.inObject != null) {
            val baseWid = selector.inObject.worldId
                ?: selector.worldId?.takeUnless { it == "*" }
                ?: defaultWorldId
            if (selector.worldId != null && selector.worldId != "*" &&
                selector.inObject.worldId != null && selector.worldId != selector.inObject.worldId
            ) {
                return SelectorResolveResult.Error("conflicting-world")
            }
            when (val r = resolveMapObject(rootScenario, selector.inObject, baseWid)) {
                is MapObjectResolveResult.Found -> r.resolved
                is MapObjectResolveResult.Error -> return SelectorResolveResult.Error(r.code)
            }
        } else null

        val targetWorldIds: List<String> = when {
            resolvedRegion != null -> listOf(resolvedRegion.worldId)
            selector.worldId == "*" -> rootScenario.effectiveSubWorlds().map { it.worldId }
            selector.worldId != null -> {
                if (rootScenario.subWorld(selector.worldId) == null) {
                    return SelectorResolveResult.Error("unknown-sub-world")
                }
                listOf(selector.worldId)
            }
            else -> {
                if (rootScenario.subWorld(defaultWorldId) == null) {
                    return SelectorResolveResult.Error("unknown-sub-world")
                }
                listOf(defaultWorldId)
            }
        }

        SubWorldStateMount.syncMounted(state)
        val sidecar = state.scriptSidecar
        val type = selector.typeId?.let { com.rustedwarfare.reforge.core.content.MapUnitNames.resolve(it, rootScenario.unitDefinitions.keys) ?: it }
        val candidates = ArrayList<SelectedEntity>()

        for (wid in targetWorldIds) {
            if (state.subWorlds?.get(wid)?.frozen == true) continue
            val swState = subWorldState(state, wid) ?: continue
            val swMap = rootScenario.mapForWorld(wid)
            val rawUnits: Collection<MutableUnit> = if (resolvedRegion != null) {
                val bounds = resolvedRegion.definition.shape.bounds()
                swState.spatialIndex.queryAllLayersBounds(bounds.minX, bounds.maxX, bounds.minY, bounds.maxY)
            } else {
                swState.units.values
            }
            val seenIds = if (resolvedRegion != null) HashSet<String>(rawUnits.size * 2 + 2) else null
            for (unit in rawUnits) {
                if (seenIds != null && !seenIds.add(unit.unitId)) continue
                if (!isSelectable(unit, swState.units, swMap)) continue
                if (resolvedRegion != null && !resolvedRegion.definition.shape.containsPoint(unit.position.x, unit.position.y)) {
                    continue
                }
                if (normalizedOwner != null && unit.ownerPlayerId != normalizedOwner) continue
                if (type != null && unit.typeId != type) continue
                if (selector.ally != null && !state.dynamicRules.areAllies(rootScenario, selector.ally, unit.ownerPlayerId)) continue
                if (selector.enemy != null && (NeutralSeats.isAnyNeutral(unit.ownerPlayerId) ||
                        state.dynamicRules.areAllies(rootScenario, selector.enemy, unit.ownerPlayerId))) continue
                if (selector.tech != null && unit.definition.techLevel != selector.tech) continue
                if (selector.filters.any { !matches(it, unit, swState) }) continue
                if (selector.tags.isNotEmpty()) {
                    var allTags = true
                    for (t in selector.tags) {
                        if (!sidecar.hasTag(unit.unitId, t) && !swState.slots.hasTag(unit, t)) {
                            allTags = false
                            break
                        }
                    }
                    if (!allTags) continue
                }
                candidates.add(SelectedEntity(wid, unit))
            }
        }

        val refPos: Position = selector.referencePosition
            ?: resolvedRegion?.definition?.shape?.center()?.let { Position(it.x, it.y) }
            ?: run {
                val refMap = rootScenario.mapForWorld(targetWorldIds.first())
                Position(refMap.widthTiles * refMap.tileWidth * 0.5, refMap.heightTiles * refMap.tileHeight * 0.5)
            }

        when (selector.sort) {
            SelectorSort.BIRTH -> candidates.sortWith(BIRTH_COMPARATOR)
            SelectorSort.NEAREST -> candidates.sortWith(
                compareBy<SelectedEntity> { distSq(refPos, it.unit.position) }
                    .then(BIRTH_COMPARATOR),
            )
            SelectorSort.FURTHEST -> candidates.sortWith(
                compareByDescending<SelectedEntity> { distSq(refPos, it.unit.position) }
                    .then(BIRTH_COMPARATOR),
            )
            SelectorSort.LOWEST_HP -> candidates.sortWith(
                compareBy<SelectedEntity> { it.unit.health ?: Double.POSITIVE_INFINITY }
                    .then(BIRTH_COMPARATOR),
            )
            SelectorSort.RANDOM -> {
                candidates.sortWith(BIRTH_COMPARATOR)
                if (candidates.size > 1) {
                    val rng = randomSource
                        ?: state.ensureMutableDynamicRules().ensureMapLogicRng(rootScenario.combatContract?.worldSeed ?: 0)
                    for (i in candidates.lastIndex downTo 1) {
                        val j = rng.nextInt(i + 1)
                        if (i != j) {
                            val tmp = candidates[i]
                            candidates[i] = candidates[j]
                            candidates[j] = tmp
                        }
                    }
                }
            }
        }

        val limit = selector.limit
        val result = if (limit != null && candidates.size > limit) {
            ArrayList(candidates.subList(0, limit))
        } else {
            candidates
        }
        return SelectorResolveResult.Matched(result)
    }

    private fun matches(filter: String, unit: MutableUnit, state: StepState): Boolean {
        val def = unit.definition
        return when (filter) {
            "complete" -> unit.constructionProgress >= 1f
            "building" -> def.building != null
            "main" -> def.building != null && def.maximumHealth != null
            "base" -> matches("main", unit, state) && !def.building!!.requiresResourcePool && !def.id.contains("turret", true)
            "command" -> def.id.equals("commandCenter", true)
            "air" -> def.movement.type == com.rustedwarfare.reforge.core.content.MovementType.AIR
            "idle" -> unit.headTask == null && unit.attackCommand == null && unit.speed == 0.0
            "builder" -> def.builder != null
            "resource" -> def.building?.requiresResourcePool == true
            "empty" -> unit.transportState?.passengerIds.isNullOrEmpty()
            "armed" -> def.combat != null
            "antiair" -> def.canAttackFlyingUnits
            "queued", "unqueued" -> state.productionLedger?.queues?.get(unit.unitId).isNullOrEmpty() == (filter == "unqueued")
            else -> false
        }
    }

    private fun isSelectable(
        unit: MutableUnit,
        worldUnits: Map<String, MutableUnit>,
        worldMap: MapDefinition,
    ): Boolean {
        if (!unit.alive || unit.deathPending || unit.reclaimed) return false
        if (unit.carriedBy != null || unit.attachment != null) return false
        if (unit.definition.attachmentModule?.empty == true) return false
        if (PlayableZoneRuntime.isUnitDormant(unit, worldUnits, worldMap)) return false
        return true
    }

    private fun subWorldState(outer: StepState, worldId: String): StepState? {
        val sw = outer.subWorlds
        if (sw == null) {
            return if (outer.activeSubWorldId == worldId) outer else null
        }
        return sw[worldId]?.state
    }

    private fun distSq(a: Position, b: Position): Double {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return dx * dx + dy * dy
    }

    private val BIRTH_COMPARATOR: Comparator<SelectedEntity> = compareBy<SelectedEntity>(
        { it.unit.objectId ?: Long.MAX_VALUE },
        { it.unit.updateKey },
        { it.unit.unitId },
    )
}

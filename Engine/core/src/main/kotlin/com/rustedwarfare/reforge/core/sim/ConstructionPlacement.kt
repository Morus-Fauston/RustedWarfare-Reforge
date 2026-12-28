package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.FootprintAnchor
import com.rustedwarfare.reforge.core.content.BuildingFootprint
import java.util.Collections
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.economy.StreamedBuildPrice
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.runtime.*

/** Geometry only: no ground, resource, unit or visibility information. */
class PlacementFootprint internal constructor(cells: List<Pair<Int, Int>>, val withinMap: Boolean) {
    val cells: List<Pair<Int, Int>> = Collections.unmodifiableList(ArrayList(cells))
}

/** Shared placement center for the authoritative construction and authorized client preview. */
object ConstructionPlacement {
    internal fun centerReach(tile: Int, first: Int, last: Int, offset: Float?): Double {
        val span = maxOf(kotlin.math.abs(first.toDouble()), kotlin.math.abs(last.toDouble()))
        // Footprint conversion applies the custom offset and a one-unit bias before truncating.
        val shift = offset?.let { kotlin.math.abs(it.toDouble() - 1.0) } ?: 0.0
        return (span + 1.0) * tile + shift
    }

    /** Native mobile nano-site contact test; this is not dynamic movement collision. */
    fun mobileOverlaps(position: Position, radius: Double, other: Position, otherRadius: Double,
                       otherIsBuilding: Boolean): Boolean {
        val dx = position.x.toFloat() - other.x.toFloat()
        val dy = position.y.toFloat() - other.y.toFloat()
        val limit = if (otherIsBuilding) 9f else maxOf(11f, radius.toFloat() + otherRadius.toFloat())
        return dx * dx + dy * dy < limit * limit
    }

    fun snap(order: Position, anchor: FootprintAnchor?): Position {
        fun coordinate(value: Double, offset: Float): Double =
            ((((value.toFloat() - offset) + 1f) * .05f).toInt() * 20f + offset).toDouble()
        return Position(coordinate(order.x, anchor?.offsetX ?: 10f), coordinate(order.y, anchor?.offsetY ?: 10f))
    }

    fun contains(widthTiles: Int, heightTiles: Int, tileWidth: Int, tileHeight: Int,
                 position: Position, radius: Double): Boolean =
        MapBounds.contains(widthTiles.toDouble() * tileWidth, heightTiles.toDouble() * tileHeight, position, radius)

    /** Outside cells remain available to the preview; truth consumers require [PlacementFootprint.withinMap]. */
    fun footprint(widthTiles: Int, heightTiles: Int, tileWidth: Int, tileHeight: Int,
                  position: Position, shape: BuildingFootprint, anchor: FootprintAnchor? = null,
                  clipToMap: Boolean = false): PlacementFootprint {
        require(widthTiles > 0 && heightTiles > 0 && tileWidth > 0 && tileHeight > 0)
        fun custom(value: Double, offset: Float, tile: Int): Long {
            // Each operation is binary32; the source's cast truncates toward zero.
            val coordinate = ((value.toFloat() - offset) + 1f) * (1f / tile.toFloat())
            require(coordinate.isFinite() && coordinate.toDouble() >= Int.MIN_VALUE.toDouble() &&
                coordinate.toDouble() <= Int.MAX_VALUE.toDouble()) { "Custom building anchor is outside its integer domain" }
            return coordinate.toInt().toLong()
        }
        val column = if (anchor == null) MapBounds.cell(position.x, tileWidth, widthTiles).toLong()
            else custom(position.x, anchor.offsetX, tileWidth)
        val row = if (anchor == null) MapBounds.cell(position.y, tileHeight, heightTiles).toLong()
            else custom(position.y, anchor.offsetY, tileHeight)
        val left = (column + shape.left.toLong()).let { if (clipToMap) maxOf(0L, it) else it }
        val right = (column + shape.right.toLong()).let { if (clipToMap) minOf(widthTiles - 1L, it) else it }
        val top = (row + shape.top.toLong()).let { if (clipToMap) maxOf(0L, it) else it }
        val bottom = (row + shape.bottom.toLong()).let { if (clipToMap) minOf(heightTiles - 1L, it) else it }
        val withinMap = left >= 0L && top >= 0L && right < widthTiles && bottom < heightTiles && left <= right && top <= bottom
        // Bound spans before multiplication, allocation, iteration or conversion back to Int.
        val columns = right - left + 1L
        val rows = bottom - top + 1L
        val limit = widthTiles.toLong() * heightTiles
        if (left < Int.MIN_VALUE || top < Int.MIN_VALUE || right > Int.MAX_VALUE || bottom > Int.MAX_VALUE ||
            columns <= 0L || rows <= 0L || columns > limit || rows > limit || columns > limit / rows)
            return PlacementFootprint(emptyList(), false)
        val cells = ArrayList<Pair<Int, Int>>()
        for (y in top..bottom) for (x in left..right) cells += x.toInt() to y.toInt()
        return PlacementFootprint(cells, withinMap)
    }
}

/** The same count predicate operates on seat observations and on the authorized command view. */
internal object PlacementRuleEvaluator {
    private data class Seen(val owner: String, val position: Position, val complete: Boolean, val tags: Set<String>, val building: Boolean)

    private fun UnitDefinition.tags(extra: Set<String>?) =
        if (extra == null) customSchema.tags + initialActionTags else customSchema.tags + extra

    fun preview(seat: PlayerObservation, defs: Map<String, UnitDefinition>, target: UnitDefinition, at: Position): PlacementRuleDefinition? {
        if (target.placementRules.isEmpty()) return null
        val known = linkedMapOf<String, Seen>()
        for (u in seat.units) {
            if (!u.alive || u.carriedBy != null) continue
            known[u.unitId] = Seen(u.ownerPlayerId, u.position, u.constructionProgress >= 1f,
                defs[u.typeId]?.tags(u.placementTags).orEmpty(), defs[u.typeId]?.building != null)
        }
        remember(known, seat.fogBuildingGhosts, defs)
        return failure(target, at, seat.playerId, seat.alliedPlayerIds, known.values,
            seat.mapWidthTiles, seat.mapHeightTiles, seat.tileWidth, seat.tileHeight)
    }

    fun check(context: SimulationContext, input: Scenario, owner: String, target: UnitDefinition, at: Position): SimulationError? {
        if (target.placementRules.isEmpty()) return null
        val state = context.currentStepState
        val known = linkedMapOf<String, Seen>()
        for (u in state.units.values) {
            if (!u.alive || u.reclaimed || u.carriedBy != null ||
                !context.matchRules.isVisibleTo(owner, u.position, u.nativeTransportPlacement)) continue
            known[u.unitId] = Seen(u.ownerPlayerId, u.position, u.constructionProgress >= 1f,
                u.definition.tags(state.slots.overlay(u)?.tags), u.definition.building != null)
        }
        remember(known, state.fogBuildingGhosts.forViewer(owner).filter {
            !context.matchRules.isVisibleTo(owner, it.position) && PlayableZoneRuntime.isPositionPlayable(it.position, input.map)
        }, input.unitDefinitions)
        return failure(target, at, owner, state.dynamicRules.alliedPlayerIdsFor(input, owner), known.values,
            input.map.widthTiles, input.map.heightTiles, input.map.tileWidth, input.map.tileHeight)
            ?.let { SimulationError("placement-rule", it.message) }
    }

    private fun remember(known: MutableMap<String, Seen>, ghosts: List<FogBuildingGhost>, defs: Map<String, UnitDefinition>) {
        for (ghost in ghosts) if (ghost.buildingUnitId !in known) {
            known[ghost.buildingUnitId] = Seen(ghost.ownerPlayerId, ghost.position, true, defs[ghost.typeId]?.tags(null).orEmpty(), true)
        }
    }

    private fun failure(target: UnitDefinition, at: Position, owner: String, allies: Set<String>, units: Collection<Seen>,
                        width: Int, height: Int, tw: Int, th: Int): PlacementRuleDefinition? {
        val building = target.building
        val cells = if (building != null && target.placementRules.any { it.eachTile } && width > 0 && height > 0)
            ConstructionPlacement.footprint(width, height, tw, th, at, building.placementFootprint, building.anchor).cells
                .map { (x, y) -> Position((x + .5) * tw, (y + .5) * th) }
        else listOf(at)
        val groups = target.placementRules.withIndex().filter { it.value.blocks }
            .groupBy { it.value.group ?: it.index }
        for (group in groups.values) {
            if (cells.isEmpty() || cells.any { cell -> group.none { (_, rule) ->
                    val point = if (rule.eachTile) cell else at
                    units.count { u ->
                        val own = u.owner == owner
                        val ally = own || u.owner in allies
                        val neutral = NeutralSeats.isSystemNeutral(u.owner)
                        val matches = when (rule.team) {
                            "own" -> own
                            "notown" -> !own
                            "enemy" -> !ally && !neutral
                            "neutral" -> neutral
                            "ally" -> ally
                            "allynotown" -> ally && !own
                            "any" -> true
                            else -> false
                        }
                        val dx = u.position.x - point.x - rule.x
                        val dy = u.position.y - point.y - rule.y
                        matches && (!rule.buildings || u.building) && (!rule.complete || u.complete) && (rule.tags.isEmpty() || rule.tags.any { it in u.tags }) &&
                            dx * dx + dy * dy <= rule.distance * rule.distance
                    } in rule.min..rule.max
                } }) return group.first().value
        }
        return null
    }
}

data class BuildGate(val pos: Double, val visible: Boolean, val locked: String?, val credits: Long?,
                     val funded: Boolean, val resources: Map<String, Double> = emptyMap(), val lockedZh: String? = null)

internal object ModBuildOrders {
    fun gates(state: StepState, input: Scenario, unit: MutableUnit): Map<String, BuildGate> {
        if (unit.definition.buildOptions.isEmpty() || !unit.alive || unit.reclaimed) return emptyMap()
        return Collections.unmodifiableMap(unit.definition.buildOptions.mapValues { gate(state, input, unit, it.value) })
    }

    private fun gate(state: StepState, input: Scenario, unit: MutableUnit, option: BuildOption): BuildGate {
        val hidden = option.visible?.test(state, input, unit) == false
        val baseLocked = (option.tech ?: 1) > unit.definition.techLevel || option.locked?.test(state, input, unit) == true ||
            !input.nukesEnabled && input.unitDefinitions[option.id]?.rules?.construction?.noNuke == true
        val alternate = if (baseLocked) null else option.alternatives.firstOrNull { it.condition.test(state,input,unit) }
        val locked = baseLocked || alternate != null
        val costs = option.price.orEmpty().filterKeys { it != "credits" }
        val funded = costs.all { (name, value) ->
            if (name == "ammo" || name == "energy") return@all state.balance(unit,name) >= value
            val local = unit.definition.customSchema.local[name]
            if (local != null) (state.slots.overlay(unit)?.resources?.get(name) ?: 0.0) - value >= maxOf(0.0, local.minimum)
            else state.global(unit.ownerPlayerId, name) - value >= maxOf(0.0, state.customResources.getValue(name).minimum)
        }
        return BuildGate(option.pos, !hidden, (alternate?.message ?: option.message).takeIf { locked }, option.creditPrice(), funded,
            Collections.unmodifiableMap(costs), (alternate?.message ?: option.messageZh).takeIf { locked })
    }

    fun denied(state: StepState, input: Scenario, unit: MutableUnit, id: String, funds: Boolean = true): SimulationError? {
        if (!input.nukesEnabled && input.unitDefinitions[id]?.rules?.construction?.noNuke == true)
            return SimulationError("nukes-disabled","This type requires nuclear weapons")
        val option = unit.definition.buildOptions[id] ?: return null
        val g = gate(state, input, unit, option)
        return when {
            !g.visible -> SimulationError("build-hidden", "Build option unavailable")
            g.locked != null -> SimulationError("build-locked", g.locked)
            funds && !g.funded -> SimulationError("build-resources", "Insufficient custom resources")
            else -> null
        }
    }

    fun check(context: SimulationContext, input: Scenario, unit: MutableUnit, action: Action): SimulationError? {
        val state = context.currentStepState
        if (unit.definition.nativeIni) when (action) {
            is RepairUnitAction -> return denied(state,input,unit,"repair")
            is ReclaimUnitAction -> return denied(state,input,unit,"reclaim")
            is UnitAction -> if (action.actionName == "setRally") return denied(state,input,unit,"setRally")
            else -> Unit
        }
        if (action is ProduceAction) return denied(state, input, unit, action.productionTypeId)
        if (action !is BuildAction) return null
        val target = input.unitDefinitions[action.buildingTypeId] ?: return null
        return denied(state, input, unit, target.id) ?: PlacementRuleEvaluator.check(context, input, unit.ownerPlayerId,
            target, ConstructionPlacement.snap(action.target, target.building?.anchor))
    }

    fun blueprint(context: SimulationContext, input: Scenario, owner: String, target: UnitDefinition, at: Position): SimulationError? {
        PlacementRuleEvaluator.check(context, input, owner, target, at)?.let { return it }
        val builders = context.units.values.filter { it.alive && it.ownerPlayerId == owner &&
            target.id in it.definition.builder?.buildingTypeIds.orEmpty() }
        if (builders.isEmpty()) return null
        var reason: SimulationError? = null
        for (worker in builders) reason = denied(context.currentStepState, input, worker, target.id, false) ?: return null
        return reason
    }

    fun settle(state: StepState, input: Scenario, unit: MutableUnit, action: Action) {
        when (action) {
            is ProduceAction -> transfer(state, input, unit, action.productionTypeId, -1)
            is CancelProductionAction -> transfer(state, input, unit, action.productionTypeId, 1)
            is CancelConstructionAction -> {
                StreamedBuildPrice.refund(state,unit.ownerPlayerId,unit.definition,unit.constructionProgress)
                val receipt = state.buildingWork.payments[unit.unitId] ?: return
                val worker = state.units[receipt.workerId]
                if (worker != null && worker.alive && worker.typeId == receipt.workerType && worker.ownerPlayerId == receipt.owner) {
                    transfer(state, input, worker, unit.typeId, 1)
                } else {
                    val price = input.unitDefinitions[receipt.workerType]?.buildOptions?.get(unit.typeId)?.price.orEmpty()
                    for ((name, amount) in price) if (name in state.customResources)
                        state.setGlobal(receipt.owner, name, state.global(receipt.owner, name) + amount)
                }
            }
            else -> Unit
        }
    }

    fun refundRemovedProducts(state: StepState, input: Scenario, unit: MutableUnit, retained: List<String>) {
        for (order in state.productionLedger?.queue(unit.unitId).orEmpty()) {
            if (order.typeId in retained) continue
            StreamedBuildPrice.refund(state,unit.ownerPlayerId,input.unitDefinitions.getValue(order.typeId),order.progress)
            transfer(state, input, unit, order.typeId, 1)
        }
    }

    fun clear(state: StepState, input: Scenario, unit: MutableUnit, refund: Boolean) {
        if (refund) refundRemovedProducts(state,input,unit,emptyList())
        state.productionLedger = state.productionLedger?.clearFactory(unit.unitId, refund)
    }

    private fun transfer(state: StepState, input: Scenario, unit: MutableUnit, id: String, sign: Int) {
        val price = unit.definition.buildOptions[id]?.price ?: return
        for ((name, amount) in price) {
            if (name == "credits" && amount >= 0.0) continue
            if (name in standardResources) {
                ModActionExecutor(state,input,state.modBus ?: ModEventActionBus()).reward(unit,mapOf(name to sign*amount))
            } else if (name in unit.definition.customSchema.local) {
                val before = state.slots.overlay(unit)?.resources?.get(name) ?: 0.0
                state.slots.setLocal(unit, name, before + sign * amount)
            } else {
                val player = unit.ownerPlayerId
                state.setGlobal(player, name, state.global(player, name) + sign * amount)
            }
        }
    }

    fun advance(context: SimulationContext, input: Scenario, worker: MutableUnit, step: Step) {
        val task = worker.tasks.firstOrNull()
        val target = task?.buildingTypeId?.let { input.unitDefinitions[it] }
        if (task?.kind != UnitTaskKind.BUILD || target == null ||
            (target.placementRules.isEmpty() && target.id !in worker.definition.buildOptions)) {
            context.matchRules.updateConstruction(worker, input, step)
            return
        }
        val state = context.currentStepState
        val position = ConstructionPlacement.snap(checkNotNull(task.target), target.building?.anchor)
        val error = denied(state, input, worker, target.id) ?:
            PlacementRuleEvaluator.check(context, input, worker.ownerPlayerId, target, position)
        if (error != null) {
            worker.taskQueue = worker.taskQueue.pop()
            worker.cancelRoute()
            worker.constructionWorking = false
            worker.constructionElapsed = 0f
            state.pendingEvents += Event(error.code, worker.unitId)
            return
        }
        val id = "constructed:${worker.ownerPlayerId}:${task.buildingNonce}"
        val fresh = id !in state.units
        context.matchRules.updateConstruction(worker, input, step)
        if (fresh && id in state.units) transfer(state, input, worker, target.id, -1)
    }
}

internal fun BuildOption.creditPrice() = price?.let { it["credits"]?.toLong()?.coerceAtLeast(0L) ?: 0L }

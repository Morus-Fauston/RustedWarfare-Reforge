package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.units.Transport
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.economy.BuildingWork

internal fun LogicNode.test(state: StepState, input: Scenario, self: MutableUnit): Boolean =
    LogicBooleanEvaluator(state, input, self).evaluate(this) as Boolean

internal class LogicBooleanEvaluator(
    private val state: StepState,
    private val input: Scenario,
    private val self: MutableUnit,
) {
    private val slots = state.slots

    fun evaluate(node: LogicNode): Any? = when (node) {
        is LogicNode.Constant -> node.value
        is LogicNode.Operation -> operation(node)
        is LogicNode.Property -> {
            val unit = if (node.receiver == null) self else evaluate(node.receiver) as? MutableUnit
            if (unit == null) empty(node.type) else read(node, unit)
        }
    }

    private fun operation(node: LogicNode.Operation): Any {
        val left = evaluate(node.left)
        val right = node.right
        when (node.op) {
            "!" -> return !(left as Boolean)
            "and", "&&" -> return left as Boolean && evaluate(checkNotNull(right)) as Boolean
            "or", "||" -> return left as Boolean || evaluate(checkNotNull(right)) as Boolean
            "==", "!=" -> {
                val other = evaluate(checkNotNull(right))
                val equal = when (left) {
                    is MutableUnit -> left === other
                    is Double -> left == other as Double
                    else -> left == other
                }
                return equal == (node.op == "==")
            }
        }
        val a = left as Double
        if (right == null) return if (node.op == "-") -a else a
        val b = evaluate(right) as Double
        return when (node.op) {
            ">" -> a > b
            "<" -> a < b
            ">=" -> a >= b
            "<=" -> a <= b
            else -> arithmetic(node.op, a, b)
        }
    }

    private fun arithmetic(op: String, a: Double, b: Double): Double = when (op) {
        "+" -> a + b
        "-" -> a - b
        "*" -> a * b
        "/" -> a / b
        "%" -> a % b
        else -> error("Invalid operation")
    }.also { require(it.isFinite()) { "Nonfinite result for $op" } }

    private fun empty(type: LogicType): Any? = when (type) {
        LogicType.BOOLEAN -> false
        LogicType.STRING -> ""
        LogicType.NUMBER -> 0.0
        LogicType.UNIT -> null
    }

    private fun read(node: LogicNode.Property, unit: MutableUnit): Any? {
        val data = slots.overlay(unit)
        val args = node.args
        return when (node.key) {
            "self" -> unit
            "attacking" -> state.primaryTarget(unit) ?: state.tacticalTarget(unit)
            "parent" -> unit.attachment?.parentId?.let(state.units::get)
            "transporting" -> unit.transportState?.passengerIds?.getOrNull(args["slot"]?.toInt() ?: 0)?.let(state.units::get)
            "customtarget1" -> data?.customTarget1?.resolve(slots)
            "customtarget2" -> data?.customTarget2?.resolve(slots)
            "memory" -> memory(data?.memory?.get(node.member), node.type)
            "tags" -> slots.hasTag(unit, args.getValue("includes").lowercase())
            "resource" -> data?.resources?.get(node.member) ?: 0.0
            "global_resource" -> state.global(unit.ownerPlayerId, node.member)
            "customtimer" -> compare((state.simulationTime - (data?.timerStart ?: 0.0)) / 60.0, node)
            "nearestunit", "numberofunitsinteam" -> search(unit, node)
            else -> scalar(unit, node)
        }
    }

    private fun scalar(unit: MutableUnit, node: LogicNode.Property): Any = when (node.key) {
        "hp" -> unit.health ?: 0.0
        "maxhp" -> slots.maxHp(unit) ?: 0.0
        "shield" -> unit.shield.toDouble()
        "energy" -> node.args["empty"]?.let { (unit.energy <= 0f) == it.toBoolean() } ?: unit.energy.toDouble()
        "ammo" -> unit.ordnance.ammo.toDouble()
        "height" -> unit.height
        "isinwater", "isoverwater", "overwater" -> input.map.isOverWater(
            MapBounds.cell(unit.position.x, input.map.tileWidth, input.map.widthTiles),
            MapBounds.cell(unit.position.y, input.map.tileHeight, input.map.heightTiles))
        "isflying", "flying" -> UnitLocomotion.isFlying(unit)
        "ismoving" -> unit.speed != 0.0
        "hastakendamage" -> (unit.health ?: 0.0) < (slots.maxHp(unit) ?: 0.0) || unit.shieldDisplayDamage > 0f
        "completed" -> BuildingWork.isReady(unit)
        else -> error("Invalid scalar")
    }

    private fun memory(cell: UnitMemory?, expected: LogicType): Any? =
        if (cell == null || cell.type != expected) empty(expected) else when (cell) {
            is UnitMemory.Number -> cell.value
            is UnitMemory.Text -> cell.value
            is UnitMemory.Flag -> cell.value
            is UnitMemory.Target -> cell.value?.resolve(slots)
        }

    private fun compare(amount: Double, node: LogicNode.Property): Any {
        if (node.type == LogicType.NUMBER) return amount
        val args = node.args
        return (args["lessthan"]?.let { amount < it.toDouble() } ?: true) &&
            (args["greaterthan"]?.let { amount > it.toDouble() } ?: true) &&
            (args["equalto"]?.let { amount == it.toDouble() } ?: true)
    }

    private fun visible(other: MutableUnit): Boolean {
        val map = input.map
        if (other.carriedBy != null || PlayableZoneRuntime.isUnitDormant(other, state.units, map)) return false
        if (other.ownerPlayerId == self.ownerPlayerId || input.automaticVision == null) return true
        val vision = state.automaticVisionSnapshots?.get(self.ownerPlayerId) ?: return false
        val point = Transport.queryPosition(other, map)
        if (!MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth, map.heightTiles.toDouble() * map.tileHeight, point, 0.0)) return false
        return vision.contains(MapBounds.cell(point.x, map.tileWidth, map.widthTiles),
            MapBounds.cell(point.y, map.tileHeight, map.heightTiles))
    }

    private fun team(player: String) = input.players.firstOrNull { it.playerId == player }?.teamId ?: player

    private fun matches(owner: String, id: String, relation: String): Boolean = when (relation) {
        "own" -> owner == id
        "ally", "allied" -> team(owner) == team(id)
        "allynotown" -> owner != id && team(owner) == team(id)
        "notown" -> owner != id
        "enemy" -> team(owner) != team(id) && (!NeutralSeats.isAnyNeutral(id) || NeutralSeats.isHostile(id))
        "neutral" -> NeutralSeats.isAnyNeutral(id)
        else -> true
    }

    private fun search(origin: MutableUnit, node: LogicNode.Property): Any? {
        val nearest = node.key == "nearestunit"
        val tag = node.args["withtag"]?.lowercase()
        val relation = node.args["relation"]?.lowercase() ?: if (nearest) "any" else "own"
        var distance = node.args["withinrange"]?.toDouble()?.let { it * it } ?: Double.POSITIVE_INFINITY
        var found: MutableUnit? = null
        var count = 0
        for (candidate in state.units.values) {
            if (!candidate.alive || candidate.reclaimed || nearest && candidate === origin) continue
            if (!matches(origin.ownerPlayerId, candidate.ownerPlayerId, relation) || !visible(candidate)) continue
            if (tag != null && !slots.hasTag(candidate, tag)) continue
            val dx = candidate.position.x - origin.position.x
            val dy = candidate.position.y - origin.position.y
            val d = dx * dx + dy * dy
            if (d > distance) continue
            count++
            if (nearest && (d < distance || found == null || candidate.unitId < found.unitId)) {
                found = candidate
                distance = d
            }
        }
        return if (nearest) found else compare(count.toDouble(), node)
    }
}

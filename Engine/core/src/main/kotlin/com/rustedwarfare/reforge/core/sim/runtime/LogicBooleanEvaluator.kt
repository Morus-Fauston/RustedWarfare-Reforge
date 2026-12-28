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
    private val source: MutableUnit? = null,
    private val random: ModEventActionBus? = null,
) {
    private val slots = state.slots

    fun evaluate(node: LogicNode): Any? = when (node) {
        is LogicNode.Constant -> node.value
        is LogicNode.Operation -> operation(node)
        is LogicNode.Call -> call(node)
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
        "ini/" -> com.rustedwarfare.reforge.core.content.internal.iniQuotient(a, b)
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

    private fun call(node: LogicNode.Call): Any? {
        fun arg(i: Int) = evaluate(node.args[i])
        fun num(i: Int) = arg(i) as Double
        return when (node.key) {
            "select" -> if (arg(0) as Boolean) arg(1) else arg(2)
            "str" -> when (val x = arg(0)) {
                is Double -> x.toString().removeSuffix(".0")
                is MutableUnit -> x.unitId
                else -> x.toString()
            }
            "substring" -> {
                val text = arg(0) as String
                val start = num(1).toInt().coerceIn(0, text.length)
                text.substring(start, num(2).toInt().coerceIn(start, text.length))
            }
            "distancebetween" -> {
                val a = arg(0) as? MutableUnit
                val b = arg(1) as? MutableUnit
                if (a == null || b == null) 0.0 else StrictMath.hypot(a.position.x - b.position.x, a.position.y - b.position.y)
            }
            in LogicBoolean.numeric -> LogicBoolean.calculate(node.key) { num(it) }
            "rnd" -> {
                val low = num(0)
                val high = num(1)
                // UI predicates preview the next draw without consuming the authoritative stream.
                val stream = random ?: ModEventActionBus().also { it.randomState = state.modBus?.randomState ?: 0L }
                val fraction = stream.sample(input.combatContract?.worldSeed ?: 0)
                (low + (high - low) * fraction).also { require(it.isFinite()) }
            }
            else -> {
                val unit = if (node.receiver == null) self else evaluate(node.receiver) as? MutableUnit
                val cell = unit?.let { slots.overlay(it)?.memory?.get(arg(0) as String) }
                if (cell?.type != node.type && node.args.size == 3) arg(2) else memory(cell, node.type)
            }
        }
    }

    private fun read(node: LogicNode.Property, unit: MutableUnit): Any? {
        val data = slots.overlay(unit)
        val args = node.args
        val progress = data?.progress
        val head = unit.taskQueue.head
        return when (node.key) {
            "self" -> unit
            "eventsource", "thisactiontarget" -> source
            "activewaypointtarget" -> head?.targetUnitId?.let(state.units::get)
            "attacking" -> state.primaryTarget(unit) ?: state.tacticalTarget(unit)
            "parent" -> (unit.attachment?.parentId ?: unit.carriedBy)?.let(state.units::get)
            "transporting" -> unit.transportState?.passengerIds?.getOrNull(args["slot"]?.toInt() ?: 0)?.let(state.units::get)
            "customtarget1" -> data?.customTarget1?.resolve(slots)
            "customtarget2" -> data?.customTarget2?.resolve(slots)
            "memory" -> memory(data?.memory?.get(node.member), node.type)
            "tags", "hastags" -> {
                val tag = args.getValue("includes").lowercase()
                if (tag.startsWith("@team/")) tag.drop(6) in state.modBus?.teamTags?.get(unit.ownerPlayerId).orEmpty()
                else slots.hasTag(unit, tag)
            }
            "hasflag" -> (progress?.flags ?: 0) and (1 shl args.getValue("id").toInt()) != 0
            "hasresources" -> args.all { (key, value) -> state.balance(unit, key) >= value.toDouble() }
            "resource" -> quantity(unit, node, args["type"] ?: node.member)
            "global_resource" -> state.global(unit.ownerPlayerId, node.member)
            "customtimer" -> compare((state.simulationTime - (data?.timerStart ?: 0.0)) / 60.0, node)
            "kills" -> compare(progress?.kills?.toDouble() ?: 0.0, node)
            "timealive" -> compare((progress?.age ?: state.simulationTime) / 60.0, node)
            "nearestunit", "numberofunitsinteam", "numberofunitsinenemyteam", "numberofunitsinallteams",
            "numberofunitsinneutralteam", "hasunitinteam" -> search(unit, node)
            "nukesenabled" -> input.nukesEnabled
            "iscontrolledbyai" -> input.players.any { it.playerId == unit.ownerPlayerId &&
                it.control == com.rustedwarfare.reforge.core.sim.PlayerControl.AI }
            "hasparent" -> unit.attachment != null || unit.carriedBy != null
            "hasactivewaypoint" -> head != null && (args["type"] == null ||
                head.kind.name.replace("_", "").equals(args["type"]?.replace("_", ""), true))
            "isattacking" -> unit.attackCommand != null || state.primaryTarget(unit) != null || state.tacticalTarget(unit) != null
            "isenergyempty" -> unit.energy <= 0f
            "isenergyfull" -> unit.energy >= unit.definition.energyCapacity
            "isoverliquid" -> input.map.isLiquid(MapBounds.cell(unit.position.x, input.map.tileWidth, input.map.widthTiles),
                MapBounds.cell(unit.position.y, input.map.tileHeight, input.map.heightTiles))
            "isoverpassabletile" -> input.map.passable(unit.position, args["type"]?.let { MovementType.valueOf(it.uppercase()) }
                ?: unit.definition.movement.type)
            "isinwater", "isoverwater", "overwater" -> input.map.isOverWater(
                MapBounds.cell(unit.position.x, input.map.tileWidth, input.map.widthTiles),
                MapBounds.cell(unit.position.y, input.map.tileHeight, input.map.heightTiles))
            "isflying", "flying" -> UnitLocomotion.isFlying(unit)
            "ismoving" -> unit.speed != 0.0
            "hastakendamage" -> (unit.health ?: 0.0) < (slots.maxHp(unit) ?: 0.0) || unit.shieldDisplayDamage > 0f
            "completed" -> BuildingWork.isReady(unit)
            else -> quantity(unit, node, node.key)
        }
    }

    private fun quantity(unit: MutableUnit, node: LogicNode.Property, key: String): Any {
        val args = node.args
        val tag = args["withtag"]?.lowercase()
        val shield = slots.overlay(unit)?.stats?.maxShield ?: unit.definition.shield?.maximum?.toDouble() ?: 0.0
        val value = if (node.key == "resource") state.balance(unit, key) else when (key) {
            "maxhp" -> slots.maxHp(unit) ?: 0.0
            "maxshield" -> shield
            "maxenergy" -> unit.definition.energyCapacity.toDouble()
            "height" -> unit.height
            "x" -> unit.position.x
            "y" -> unit.position.y
            "dir" -> unit.heading
            "teamid" -> input.players.indexOfFirst { it.playerId == unit.ownerPlayerId }.toDouble()
            "transportingcount" -> unit.transportState?.passengerIds.orEmpty().count { id ->
                tag == null || state.units[id]?.let { slots.hasTag(it, tag) } == true
            }.toDouble()
            "numberofattachedunits" -> state.units.values.count {
                it.alive && it.attachment?.parentId == unit.unitId && (tag == null || slots.hasTag(it, tag)) &&
                    (args["slot"] == null || it.attachment?.slot?.number == args["slot"]?.toInt())
            }.toDouble()
            "queuesize" -> queueCount(unit, tag).toDouble()
            "ammoincludingqueued" -> state.balance(unit, "ammo") + queuedAmmo(unit) + unit.ordnance.queue.size +
                unit.customActionState.queue.count { it.action.ammoProduction != null }
            else -> state.balance(unit, key)
        }
        val maximum = when (key) {
            "hp" -> slots.maxHp(unit)
            "energy" -> unit.definition.energyCapacity.toDouble()
            "shield" -> shield
            else -> (unit.definition.customSchema.local[key] ?: state.customResources[key])?.maximum
        }
        return compare(value, node, maximum)
    }

    private fun queuedAmmo(unit: MutableUnit): Double {
        val queue = state.modBus?.actors?.get(unit.worldId to unit.unitId)?.queue ?: return 0.0
        val actions = state.actionSet(unit, input)?.actions ?: return 0.0
        var pending = 0.0
        for (order in queue) {
            val action = actions[order.name] ?: continue
            for (change in action.resources) if (change.key == "ammo")
                pending += ((change.value as LogicNode.Constant).value as Double).coerceAtLeast(0.0)
            // Expressions may use random draws. Only count static increments known before completion.
            for (change in action.addLogic) if (change.key == "ammo" && change.value is LogicNode.Constant)
                pending += (change.value.value as Double).coerceAtLeast(0.0)
        }
        return pending
    }

    private fun queueCount(unit: MutableUnit, tag: String?): Int {
        val jobs = state.productionLedger?.queues?.get(unit.unitId).orEmpty()
        if (tag != null) return state.productionLedger?.queue(unit.unitId).orEmpty().count {
            val definition = input.unitDefinitions[it.typeId]
            tag in definition?.customSchema?.tags.orEmpty() || tag in definition?.initialActionTags.orEmpty()
        }
        return jobs.size + (state.modBus?.actors?.get(unit.worldId to unit.unitId)?.queue?.size ?: 0) +
            unit.ordnance.queue.size + if (jobs.isEmpty()) unit.customActionState.queue.size else 0
    }

    private fun memory(cell: UnitMemory?, expected: LogicType): Any? =
        if (cell == null || cell.type != expected) empty(expected) else when (cell) {
            is UnitMemory.Number -> cell.value
            is UnitMemory.Text -> cell.value
            is UnitMemory.Flag -> cell.value
            is UnitMemory.Target -> cell.value?.resolve(slots)
        }

    private fun compare(amount: Double, node: LogicNode.Property, maximum: Double? = null): Any {
        if (node.type == LogicType.NUMBER) return amount
        val args = node.args
        return (args["empty"]?.let { (amount <= 0.0) == it.toBoolean() } ?: true) &&
            (args["full"]?.let { (maximum != null && amount >= maximum) == it.toBoolean() } ?: true) &&
            (args["lessthan"]?.let { amount < it.toDouble() } ?: true) &&
            (args["greaterthan"]?.let { amount > it.toDouble() } ?: true) &&
            (args["equalto"]?.let { amount == it.toDouble() } ?: true)
    }

    fun visible(other: MutableUnit): Boolean {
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

    fun matches(owner: String, id: String, relation: String): Boolean = when (relation) {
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
        val relation = when (node.key) {
            "numberofunitsinenemyteam" -> "enemy"
            "numberofunitsinallteams" -> "any"
            "numberofunitsinneutralteam" -> "neutral"
            else -> node.args["relation"]?.lowercase() ?: if (nearest) "any" else "own"
        }
        var distance = node.args["withinrange"]?.toDouble()?.let { it * it } ?: Double.POSITIVE_INFINITY
        var found: MutableUnit? = null
        var count = 0
        for (candidate in state.units.values) {
            if (!candidate.alive || candidate.reclaimed || nearest && candidate === origin) continue
            if (!matches(origin.ownerPlayerId, candidate.ownerPlayerId, relation) || !visible(candidate)) continue
            if (!nearest && !node.args["incompletebuildings"].toBoolean() && !BuildingWork.isReady(candidate)) continue
            if (node.args["aggressiveteam"].toBoolean() && !NeutralSeats.isHostile(candidate.ownerPlayerId)) continue
            if (node.args["withouttag"]?.let { slots.hasTag(candidate, it.lowercase()) } == true) continue
            val dx = candidate.position.x - origin.position.x
            val dy = candidate.position.y - origin.position.y
            val d = dx * dx + dy * dy
            if (d > distance) continue
            if (node.args["factoryqueue"].toBoolean()) count += queueCount(candidate, tag)
            if (tag != null && !slots.hasTag(candidate, tag)) continue
            count++
            if (nearest && (d < distance || found == null || candidate.unitId < found.unitId)) {
                found = candidate
                distance = d
            }
        }
        if (node.key == "hasunitinteam" && node.args.keys.none { it in setOf("greaterthan", "lessthan", "equalto") })
            return count > 0
        return if (nearest) found else compare(count.toDouble(), node)
    }
}

internal fun MapDefinition.passable(point: com.rustedwarfare.reforge.core.sim.Position, type: MovementType): Boolean =
    validModPosition(point) && (type == MovementType.AIR || !blockingFor(type).isBlocked(
        MapBounds.cell(point.x, tileWidth, widthTiles), MapBounds.cell(point.y, tileHeight, heightTiles)))

internal fun StepState.balance(unit: MutableUnit, key: String): Double = when (key) {
    "credits" -> productionLedger?.preciseBalances?.get(unit.ownerPlayerId)
        ?: productionLedger?.integerBalances?.get(unit.ownerPlayerId)?.toDouble() ?: 0.0
    "hp" -> unit.health?.takeUnless { it == Double.MIN_VALUE } ?: 0.0
    "shield" -> unit.shield.toDouble()
    "energy" -> unit.energy.toDouble()
    "ammo" -> if (unit.usesOrdnance()) unit.ordnance.ammo.toDouble() else slots.overlay(unit)?.progress?.ammo ?: 0.0
    else -> if (key in unit.definition.customSchema.local) slots.overlay(unit)?.resources?.get(key) ?: 0.0
        else global(unit.ownerPlayerId, key)
}

internal fun MutableUnit.usesOrdnance() = definition.nuclearSilo != null ||
    definition.customActions?.actions?.any { it.ammoProduction != null } == true ||
    definition.combat?.namedWeapons?.ordered?.any { it.interception != null } == true

internal fun MapDefinition.validModPosition(point: com.rustedwarfare.reforge.core.sim.Position) =
    point.x.isFinite() && point.y.isFinite() && point.x >= 0 && point.y >= 0 &&
        point.x < widthTiles.toDouble() * tileWidth && point.y < heightTiles.toDouble() * tileHeight &&
        PlayableZoneRuntime.isPositionPlayable(point, this)

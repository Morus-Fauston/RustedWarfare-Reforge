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
    private val eventData: Map<String,UnitMemory> = emptyMap(),
    private val repeatIndex: Int = 0,
) {
    private val slots = state.slots

    fun evaluate(node: LogicNode): Any? = when (node) {
        is LogicNode.Constant -> node.value
        is LogicNode.Operation -> operation(node)
        is LogicNode.Call -> call(node)
        is LogicNode.Property -> {
            when (val unit = if (node.receiver == null) self else evaluate(node.receiver)) {
                is MutableUnit -> read(node,unit)
                is UnitMarker -> readMarker(node,unit)
                else -> empty(node.type)
            }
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
        if (node.op == "+" && left is String) {
            val suffix = evaluate(checkNotNull(right)) as String
            require(left.length + suffix.length <= 16384) { "Memory string too long" }
            return left + suffix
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
            "chain==","chain!=","chain<","chain>","chain<=","chain>=" -> {
                var left = num(0)
                for (index in 1 until node.args.size) {
                    val right = num(index)
                    val matches = when (node.key) {
                        "chain==" -> left == right
                        "chain!=" -> left != right
                        "chain<" -> left < right
                        "chain>" -> left > right
                        "chain<=" -> left <= right
                        else -> left >= right
                    }
                    if (!matches) return false
                    left = right
                }
                true
            }
            "length" -> (arg(0) as String).length.toDouble()
            "unitText" -> when (val value = arg(0)) {
                is MutableUnit -> "${value.typeId}(${value.unitId})"
                is UnitMarker -> "marker"
                else -> "null"
            }
            "hasflag" -> {
                val unit = if (node.receiver == null) self else evaluate(node.receiver) as? MutableUnit
                val id = num(0).toInt()
                id in 0..31 && ((unit?.let(slots::overlay)?.progress?.flags ?: 0) and (1 shl id)) != 0
            }
            "arraySize", "arrayCell", "arrayContains" -> {
                val unit = if (node.receiver == null) self else evaluate(node.receiver) as? MutableUnit
                val data = unit?.let(slots::overlay)
                val name = arg(0) as String
                if (node.key == "arrayContains") {
                    val value = arg(1)
                    return data?.memory?.any { (key,cell) ->
                        key.startsWith("$name[") && memory(cell,cell.type) == value
                    } == true
                }
                if (node.key == "arraySize") data?.arraySize(name) ?: 0.0
                else memory(data?.memory?.get("$name[${num(1).toInt()}]"),node.type)
            }
            "createmarker" -> {
                val x = num(0)
                val y = num(1)
                val height = num(2)
                val owner = when (val id = num(3).toInt()) {
                    -2 -> NeutralSeats.HOSTILE_ID
                    else -> input.players.getOrNull(id)?.playerId ?: NeutralSeats.PASSIVE_ID
                }
                UnitMarker(com.rustedwarfare.reforge.core.sim.Position(x,y),height,num(4),owner)
            }
            "getasmarker", "getoffsetabsolute", "getoffsetrelative" -> {
                val base = (if (node.receiver == null) self else evaluate(node.receiver)).marker() ?: return null
                if (node.key == "getasmarker") base else base.offset(num(0),num(1),num(2),num(3),node.key == "getoffsetrelative")
            }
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
            "distance", "distancesquared", "direction","distancebetween", "distancebetweensquared", "directionbetween" -> {
                val dx: Double
                val dy: Double
                if (node.args.size == 4) {
                    val x = num(0)
                    val y = num(1)
                    dx = num(2) - x
                    dy = num(3) - y
                } else {
                    val a = arg(0).marker() ?: return 0.0
                    val b = arg(1).marker() ?: return 0.0
                    dx = b.position.x - a.position.x
                    dy = b.position.y - a.position.y
                }
                when (node.key) {
                    "distancesquared","distancebetweensquared" -> dx * dx + dy * dy
                    "direction","directionbetween" -> StrictMath.toDegrees(StrictMath.atan2(dy,dx))
                    else -> StrictMath.hypot(dx,dy)
                }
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
                val key = arg(0) as String
                val cell = if (node.key == "eventdata") eventData[key] else unit?.let { slots.overlay(it)?.memory?.get(key) }
                if (cell?.type != node.type && node.args.size == 3) arg(2) else memory(cell, node.type)
            }
        }
    }

    private fun readMarker(node: LogicNode.Property, point: UnitMarker): Any? = when (node.key) {
        "x" -> compare(point.position.x,node)
        "y" -> compare(point.position.y,node)
        "dir" -> compare(point.heading,node)
        "height" -> compare(point.height,node)
        "teamid" -> compare(input.players.indexOfFirst { it.playerId == point.owner }.toDouble(),node)
        "teamname" -> team(point.owner)
        "playername" -> point.owner
        "self" -> point
        "timealive" -> compare(state.simulationTime/60.0,node)
        "isinmap" -> input.map.validModPosition(point.position)
        "nearestunit", "globalsearchforfirstunit" -> search(null,node,point)
        else -> empty(node.type)
    }

    private fun read(node: LogicNode.Property, unit: MutableUnit): Any? {
        val data = slots.overlay(unit)
        val args = node.args
        val progress = data?.progress
        val head = unit.taskQueue.head
        return when (node.key) {
            "teamname" -> team(unit.ownerPlayerId)
            "playername" -> unit.ownerPlayerId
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
            "transportingunitwithtags" -> unit.transportState?.passengerIds.orEmpty().any { id ->
                state.units[id]?.let { slots.hasTag(it,args.getValue("includes").lowercase()) } == true
            }
            "attachment" -> unit.attachmentIds.toSortedMap().values.firstNotNullOfOrNull { id ->
                state.units[id]?.takeIf { child ->
                    val slot = child.attachment?.slot
                    child.alive && (args["slot"]?.let { slot?.policy?.name.equals(it,true) || slot?.number == it.toIntOrNull() } != false) &&
                        (args["withtag"]?.let { slots.hasTag(child,it.lowercase()) } != false)
                }
            }
            "isresourcelargerthan" -> state.balance(unit,args.getValue("source")) >
                state.balance(unit,args.getValue("comparetarget")) + (args["bymorethan"]?.toDouble() ?: 0.0)
            "hasresources" -> args.all { (key, value) -> state.balance(unit, key) >= value.toDouble() }
            "resource" -> quantity(unit, node, args["type"] ?: node.member)
            "global_resource" -> state.global(unit.ownerPlayerId, node.member)
            "customtimer" -> compare((state.simulationTime - (data?.timerStart ?: 0.0)) / 60.0, node)
            "kills" -> compare(progress?.kills?.toDouble() ?: 0.0, node)
            "timealive" -> compare((progress?.age ?: state.simulationTime) / 60.0, node)
            "nearestunit", "globalsearchforfirstunit", "numberofunitsinteam", "numberofunitsinenemyteam", "numberofunitsinallteams",
            "numberofunitsinneutralteam", "numberofunitsinaggressiveteam", "numberofunitsinallyteam", "numberofunitsinallynotownteam", "hasunitinteam" -> search(unit, node)
            "nukesenabled" -> input.nukesEnabled
            "iscontrolledbyai" -> input.players.any { it.playerId == unit.ownerPlayerId &&
                it.control == com.rustedwarfare.reforge.core.sim.PlayerControl.AI }
            "hasparent" -> (unit.attachment?.parentId ?: unit.carriedBy)?.let(state.units::get)?.let { parent ->
                args["withtag"]?.let { slots.hasTag(parent,it.lowercase()) } != false
            } == true
            "hasactivewaypoint" -> head != null && (args["type"] == null ||
                head.kind.name.replace("_", "").equals(args["type"]?.replace("_", ""), true))
            "isattacking" -> unit.attackCommand != null || state.primaryTarget(unit) != null || state.tacticalTarget(unit) != null
            "isenergyempty" -> (unit.energy <= 0f) == (args["empty"]?.toBoolean() ?: true)
            "isammoempty" -> (state.balance(unit,"ammo") <= 0.0) == (args["empty"]?.toBoolean() ?: true)
            "isenergyrecharging" -> unit.definition.energy?.needsFullRecharge == true && unit.energyRecharging
            "isinmap" -> input.map.validModPosition(unit.position)
            "isatgroundheight" -> unit.height <= 1.0
            "isoveropenland" -> input.map.passable(unit.position,MovementType.LAND)
            "isoverclift", "isovercliff" -> input.map.isCliff(MapBounds.cell(unit.position.x,input.map.tileWidth,input.map.widthTiles),
                MapBounds.cell(unit.position.y,input.map.tileHeight,input.map.heightTiles))
            "isenergyfull" -> unit.energy >= unit.energyLimit
            "isoverliquid" -> input.map.isLiquid(MapBounds.cell(unit.position.x, input.map.tileWidth, input.map.widthTiles),
                MapBounds.cell(unit.position.y, input.map.tileHeight, input.map.heightTiles))
            "isoverpassabletile" -> if (args["type"].equals("building",true)) {
                val map = input.map
                map.validModPosition(unit.position) && !map.isFoundationBlocked(
                    MapBounds.cell(unit.position.x,map.tileWidth,map.widthTiles),
                    MapBounds.cell(unit.position.y,map.tileHeight,map.heightTiles),MovementType.LAND)
            } else input.map.passable(unit.position, args["type"]?.let { MovementType.valueOf(it.uppercase()) }
                ?: unit.definition.movement.type)
            "isinwater", "isoverwater", "overwater" -> input.map.isOverWater(
                MapBounds.cell(unit.position.x, input.map.tileWidth, input.map.widthTiles),
                MapBounds.cell(unit.position.y, input.map.tileHeight, input.map.heightTiles))
            "isunderwater" -> UnitLocomotion.isSubmerged(unit)
            "isflying", "flying" -> UnitLocomotion.isFlying(unit)
            "isreversing" -> unit.speed < 0.0
            "isonneutralteam" -> NeutralSeats.isPassive(unit.ownerPlayerId)
            "isattopspeed" -> {
                val speed = unit.definition.movement.moveSpeed * (data?.stats?.speed ?: 1.0)
                speed > 0.0 && unit.speed >= speed
            }
            "ismoving" -> unit.speed != 0.0
            "lastconverted" -> compare((state.simulationTime - (data?.convertedAt ?: 0.0)) / 60.0,node)
            "lastdamagedby" -> data?.attacker?.resolve(slots)
            "hastakendamage" -> if (args.isEmpty()) (unit.health ?: 0.0) < (slots.maxHp(unit) ?: 0.0) ||
                unit.shieldDisplayDamage > 0f else compare(data?.damagedAt?.let { (state.simulationTime - it) / 60.0 } ?: 1e9,node)
            "istransportunloading" -> unit.transportState?.unloading == true
            "teamdefeatedtech", "teamwipedout" -> state.units.values.none {
                it.alive && !it.reclaimed && it.attachment == null && it.ownerPlayerId == unit.ownerPlayerId &&
                    (node.key == "teamwipedout" || BuildingWork.isReady(it) &&
                        com.rustedwarfare.reforge.core.sim.economy.MatchRuleEngine.isStandardSurvivalDefinition(it.definition))
            }
            "teamvictory" -> state.matchRuntime?.winningPlayerIds?.contains(unit.ownerPlayerId) == true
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
            "maxenergy" -> unit.energyLimit.toDouble()
            "speed" -> unit.speed
            "index" -> repeatIndex.toDouble()
            "pricecredits" -> (unit.definition.build?.price ?: unit.definition.construction?.price ?: 0L).toDouble()
            "maxmovespeed" -> unit.definition.movement.moveSpeed * (slots.overlay(unit)?.stats?.speed ?: 1.0)
            "mapwidth" -> input.map.widthTiles.toDouble() * input.map.tileWidth
            "mapheight" -> input.map.heightTiles.toDouble() * input.map.tileHeight
            "builtamount" -> unit.constructionProgress.toDouble()
            "height" -> unit.height
            "x" -> unit.position.x
            "y" -> unit.position.y
            "dir" -> unit.heading
            "id" -> (unit.objectId ?: 0L).toDouble()
            "teamid" -> input.players.indexOfFirst { it.playerId == unit.ownerPlayerId }.toDouble()
            "transportingcount" -> unit.transportState?.passengerIds.orEmpty().count { id ->
                tag == null || state.units[id]?.let { slots.hasTag(it, tag) } == true
            }.toDouble()
            "numberofattachedunits" -> state.units.values.count {
                it.alive && it.attachment?.parentId == unit.unitId && (tag == null || slots.hasTag(it, tag)) &&
                    (args["slot"] == null || it.attachment?.slot?.number == args["slot"]?.toInt())
            }.toDouble()
            "queuesize" -> args["withactiontag"]?.let { actionTag ->
                val actions = state.actionSet(unit,input)?.actions.orEmpty()
                state.modBus?.actors?.get(unit.worldId to unit.unitId)?.queue.orEmpty().count {
                    actionTag.lowercase() in actions[it.name]?.control?.tags.orEmpty()
                }.toDouble()
            } ?: queueCount(unit, tag).toDouble()
            "energyincludingqueued" -> unit.energy.toDouble() + queuedResource(unit,"energy")
            "ammoincludingqueued" -> state.balance(unit, "ammo") + queuedResource(unit,"ammo") + unit.ordnance.queue.size +
                unit.customActionState.queue.count { it.action.ammoProduction != null }
            else -> state.balance(unit, key)
        }
        val maximum = when (key) {
            "hp" -> slots.maxHp(unit)
            "energy" -> unit.energyLimit.toDouble()
            "shield" -> shield
            else -> (unit.definition.customSchema.local[key] ?: state.customResources[key])?.maximum
        }
        return compare(value, node, maximum)
    }

    private fun queuedResource(unit: MutableUnit, key: String): Double {
        val queue = state.modBus?.actors?.get(unit.worldId to unit.unitId)?.queue ?: return 0.0
        val actions = state.actionSet(unit, input)?.actions ?: return 0.0
        var pending = 0.0
        for (order in queue) {
            val action = actions[order.name] ?: continue
            for (change in action.resources) if (change.key == key)
                pending += ((change.value as LogicNode.Constant).value as Double).coerceAtLeast(0.0)
            // Expressions may use random draws. Only count static increments known before completion.
            for (change in action.addLogic) if (change.key == key && change.value is LogicNode.Constant)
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
            is UnitMemory.Marker -> cell.value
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
        "aggressive" -> NeutralSeats.isHostile(id)
        else -> true
    }

    private fun search(origin: MutableUnit?, node: LogicNode.Property, point: UnitMarker? = null): Any? {
        val pos = origin?.position ?: checkNotNull(point).position
        val player = origin?.ownerPlayerId ?: checkNotNull(point).owner
        val first = node.key == "globalsearchforfirstunit"
        val nearest = first || node.key == "nearestunit"
        val tag = node.args["withtag"]?.lowercase()
        val relation = when (node.key) {
            "numberofunitsinenemyteam" -> "enemy"
            "numberofunitsinallteams" -> "any"
            "numberofunitsinneutralteam" -> "neutral"
            "numberofunitsinaggressiveteam" -> "aggressive"
            "numberofunitsinallyteam" -> "ally"
            "numberofunitsinallynotownteam" -> "allynotown"
            else -> node.args["relation"]?.lowercase() ?: if (nearest) "any" else "own"
        }
        var distance = node.args["withinrange"]?.toDouble()?.let { it * it } ?: Double.POSITIVE_INFINITY
        var found: MutableUnit? = null
        var count = 0
        for (candidate in state.units.values) {
            if (!candidate.alive || candidate.reclaimed || nearest && !first && candidate === origin) continue
            if (!matches(player, candidate.ownerPlayerId, relation) || !visible(candidate)) continue
            if (!nearest && !node.args["incompletebuildings"].toBoolean() && !BuildingWork.isReady(candidate)) continue
            if (node.args["aggressiveteam"].toBoolean() && !NeutralSeats.isHostile(candidate.ownerPlayerId)) continue
            if (node.args["withouttag"]?.let { slots.hasTag(candidate, it.lowercase()) } == true) continue
            val dx = candidate.position.x - pos.x
            val dy = candidate.position.y - pos.y
            val d = dx * dx + dy * dy
            if (d > distance) continue
            if (node.args["factoryqueue"].toBoolean()) count += queueCount(candidate, tag)
            if (tag != null && !slots.hasTag(candidate, tag)) continue
            if (first) return candidate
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

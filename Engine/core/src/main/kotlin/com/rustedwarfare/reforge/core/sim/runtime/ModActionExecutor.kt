package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.tactics.*

internal class ModActionExecutor(
    private val state: StepState,
    private val input: Scenario,
    private val bus: ModEventActionBus,
    private val context: SimulationContext? = null,
) {
    var source: MutableUnit? = null
    private val slots = state.slots
    private var remaining = 0
    private var births = 4096

    private fun bind(unit: MutableUnit, node: LogicNode): LogicNode = when (node) {
        is LogicNode.Property -> if (node.key == "eventsource") LogicNode.Constant(LogicType.UNIT, source)
        else if (node.key == "tags") {
            val who = if (node.receiver == null) unit else eval(unit, node.receiver) as? MutableUnit
            val tag = node.args.getValue("includes").lowercase()
            val has = when {
                who == null -> false
                tag.startsWith("@team/") -> tag.removePrefix("@team/") in bus.teamTags[who.ownerPlayerId].orEmpty()
                else -> slots.hasTag(who, tag)
            }
            LogicNode.Constant(LogicType.BOOLEAN, has)
        } else if (node.receiver == null) node else LogicNode.Property(node.type, bind(unit, node.receiver), node.key, node.member, node.args)
        is LogicNode.Operation -> LogicNode.Operation(node.type, node.op, bind(unit, node.left), node.right?.let { bind(unit, it) })
        else -> node
    }

    private fun eval(unit: MutableUnit, node: LogicNode?) = node?.let { LogicBooleanEvaluator(state, input, unit).evaluate(bind(unit, it)) }

    fun triggered(unit: MutableUnit, action: ModAction) = eval(unit, action.trigger) == true
    fun available(unit: MutableUnit, action: ModAction) =
        eval(unit, action.visible) != false && eval(unit, action.active) != false && eval(unit, action.locked) != true &&
            affordable(unit, action.price)

    private fun balance(unit: MutableUnit, key: String): Double {
        val owner = unit.ownerPlayerId
        val ledger = state.productionLedger
        return when {
            key == "credits" -> ledger?.preciseBalances?.get(owner) ?: ledger?.integerBalances?.get(owner)?.toDouble() ?: 0.0
            key in unit.definition.customSchema.local -> slots.overlay(unit)?.resources?.get(key) ?: 0.0
            else -> state.global(owner, key)
        }
    }

    private fun affordable(unit: MutableUnit, price: Map<String, Double>) = price.all { (key, cost) ->
        val floor = unit.definition.customSchema.local[key]?.minimum ?: state.customResources[key]?.minimum ?: 0.0
        balance(unit, key) - cost >= maxOf(0.0, floor)
    }

    private fun settle(unit: MutableUnit, amounts: Map<String, Double>, sign: Double) {
        for ((key, amount) in amounts) {
            val owner = unit.ownerPlayerId
            val delta = amount * sign
            val value = balance(unit, key) + delta
            when {
                key == "credits" -> {
                    val ledger = state.productionLedger ?: continue
                    if (owner !in ledger.balances) continue
                    state.productionLedger = if (delta > 0) ledger.refund(owner, delta.toLong())
                    else ledger.charge(owner, minOf(balance(unit, key).toLong(), -delta.toLong()))
                }
                key in unit.definition.customSchema.local -> slots.setLocal(unit, key, value)
                else -> state.setGlobal(owner, key, value)
            }
        }
    }

    private fun compute(old: Double, op: String, amount: Double) = when (op) {
        "+=" -> old + amount
        "-=" -> old - amount
        "*=" -> old * amount
        "/=" -> old / amount
        else -> amount
    }.also { require(it.isFinite()) }

    private fun value(unit: MutableUnit, item: ModAssignment, data: UnitInstanceOverlay): UnitMemory {
        val result = eval(unit, item.value)
        return when (item.value.type) {
            LogicType.NUMBER -> UnitMemory.Number(compute((data.memory[item.key] as? UnitMemory.Number)?.value ?: 0.0,
                item.op, result as Double))
            LogicType.STRING -> UnitMemory.Text(result as String)
            LogicType.BOOLEAN -> UnitMemory.Flag(result as Boolean)
            LogicType.UNIT -> UnitMemory.Target((result as? MutableUnit)?.takeIf { it.alive && slots[it.slotIndex] === it }?.let(slots::reference))
        }
    }

    fun execute(unit: MutableUnit, actor: ModActor, action: ModAction, point: Position? = null, depth: Int = 0) {
        if (depth >= 10 || slots[unit.slotIndex] !== unit) return
        if (depth == 0) remaining = 10000 else if (remaining-- <= 0) return
        val living = unit.alive
        if (action.name in actor.cooldown || eval(unit, action.condition) == false || eval(unit, action.active) == false ||
            eval(unit, action.locked) == true || !affordable(unit, action.price)) return
        if (action.cooldown > 0) actor.cooldown[action.name] = action.cooldown
        settle(unit, action.price, -1.0)
        settle(unit, action.resources, 1.0)
        val data = slots.edit(unit)
        if (action.reset) data.patch("action", null)
        for (item in action.stats) stat(unit, data, item)
        if (action.stats.isNotEmpty() || action.reset) refresh(unit, data)
        for (item in action.memory) data.setMemory(unit.definition, item.key, value(unit, item, data))
        data.tags.addAll(action.add)
        data.tags.removeAll(action.remove)
        if (action.teamAdd.isNotEmpty() || action.teamRemove.isNotEmpty()) {
            val tags = bus.teamTags.getOrPut(unit.ownerPlayerId) { sortedSetOf() }
            tags.addAll(action.teamAdd)
            tags.removeAll(action.teamRemove)
        }
        state.pendingEvents += Event("mod-action:" + action.name, unit.unitId)
        val receiver = eval(unit, action.message) as? MutableUnit
        if (receiver != null && receiver.alive) bus.emit(receiver, "newMessage", unit, action.tags,
            action.payload.associate { it.key to value(unit, it, data) })
        for (spawn in action.spawns) spawn(unit, spawn)
        if (unit.alive) waypoint(unit, action, point)
        val set = unit.definition.modActions ?: return
        if (depth < 9 && action.direct.isNotEmpty() && eval(unit, action.chainIf) != false) {
            val count = (eval(unit, action.repeat) as? Double)?.toInt()?.coerceIn(0, 10000) ?: 1
            chain@ for (i in 0 until count) for (name in action.direct) {
                if (remaining <= 0 || unit.definition.modActions !== set || living != unit.alive) break@chain
                execute(unit, actor, set.actions.getValue(name), point, depth + 1)
            }
        }
        if (!unit.alive || set !== unit.definition.modActions) return
        for (name in action.queued) bus.enqueue(unit, actor, set.actions.getValue(name), point)
        if (action.convert != null) convert(unit, actor, action, data)
        if (action.delete) {
            if (unit.health != null) unit.health = 0.0 else unit.destroyedWithoutHealth = true
            checkNotNull(context).combat.processDeath(unit)
        }
    }

    private fun stat(unit: MutableUnit, data: UnitInstanceOverlay, item: ModAssignment) {
        val patch = data.patches["action"] ?: StatPatch()
        val amount = eval(unit, item.value) as Double
        fun change(old: Double) = compute(old, item.op, amount).coerceIn(0.0, 1e12)
        val next = when (item.key) {
            "maxhp" -> patch.copy(maxHp = change(patch.maxHp ?: unit.definition.maximumHealth ?: 1.0).coerceAtLeast(1.0))
            "maxshield" -> patch.copy(maxShield = change(patch.maxShield ?: unit.definition.shield?.maximum?.toDouble() ?: 0.0))
            "armour" -> patch.copy(armour = change(patch.armour ?: unit.definition.durability?.armor?.reduction ?: 0.0))
            "damage", "shootdamagemultiplier" -> patch.copy(damage = change(patch.damage))
            "firerate", "shootdelaymultiplier" -> patch.copy(fireRate = change(patch.fireRate))
            "movespeed" -> {
                val base = unit.definition.movement.moveSpeed
                patch.copy(speed = if (base > 0) change(patch.speed * base) / base else 0.0)
            }
            "fogofwarsightrange" -> patch.copy(sight = change((patch.sight ?: unit.definition.fogOfWarSightRange).toDouble()).toInt())
            "hp" -> patch.also { if (unit.alive) unit.health = unit.health?.let { change(it).coerceAtLeast(1.0) } }
            else -> patch.also { unit.shield = change(unit.shield.toDouble()).toFloat() }
        }
        data.patch("action", next)
    }

    private fun refresh(unit: MutableUnit, data: UnitInstanceOverlay) {
        unit.terrainSpeedMultiplier = data.stats.speed
        slots.maxHp(unit)?.let { max -> unit.health = unit.health?.coerceAtMost(max) }
        unit.shield = unit.shield.coerceAtMost(data.stats.maxShield?.toFloat() ?: unit.definition.shield?.maximum ?: 0f)
    }

    private fun convert(unit: MutableUnit, actor: ModActor, action: ModAction, data: UnitInstanceOverlay) {
        val before = unit.definition
        val queue = unit.customActionState.queue
        val target = input.unitDefinitions.getValue(checkNotNull(action.convert))
        CustomUnitActions.convert(unit, target)
        if (before.id != target.id && unit.productionOrigin != null)
            unit.clearOriginsForFork(clearProduction = true, clearScout = false)
        state.productionLedger = CustomUnitActions.reconcilePostConversion(unit, before, input.unitDefinitions, queue,
            false, state.productionLedger)
        if (!action.keepTags) {
            data.tags.clear()
            data.tags.addAll(target.initialActionTags)
        }
        action.keepFields?.let { keep ->
            val p = data.patches["action"] ?: return@let
            data.patch("action", StatPatch(p.maxHp.takeIf { "maxhp" in keep }, p.maxShield.takeIf { "maxshield" in keep },
                p.armour.takeIf { "armour" in keep }, if ("damage" in keep || "shootdamagemultiplier" in keep) p.damage else 1.0,
                if ("firerate" in keep || "shootdelaymultiplier" in keep) p.fireRate else 1.0,
                speed = if ("movespeed" in keep) p.speed else 1.0, sight = p.sight.takeIf { "fogofwarsightrange" in keep }))
        }
        val names = target.modActions?.actions.orEmpty()
        actor.cooldown.keys.retainAll(names.keys)
        actor.queue.removeAll { it.name !in names }
        refresh(unit, data)
    }

    private fun offset(unit: MutableUnit, x: Double, y: Double, relative: Boolean): Position {
        val radians = StrictMath.toRadians(if (relative) unit.heading else 0.0)
        val cos = StrictMath.cos(radians)
        val sin = StrictMath.sin(radians)
        return MapBounds.clamp(input.map, Position(unit.position.x + x * cos - y * sin, unit.position.y + y * cos + x * sin))
    }

    private fun spawn(unit: MutableUnit, spawn: ModSpawn) {
        val owner = when {
            spawn.neutral -> NeutralSeats.PASSIVE_ID
            spawn.attacker -> source?.ownerPlayerId ?: unit.ownerPlayerId
            spawn.owner != null -> NeutralSeats.normalizeOwnerId(spawn.owner)
            else -> unit.ownerPlayerId
        }
        if (!NeutralSeats.isDeclaredOrSystemOwner(owner, input.players)) return
        val seed = input.combatContract?.worldSeed ?: 0
        fun random(scale: Double) = if (scale == 0.0) 0.0 else (bus.sample(seed) * 2.0 - 1.0) * scale
        repeat(spawn.count) {
            if (births-- <= 0) return
            if (spawn.chance < 1 && bus.sample(seed) >= spawn.chance) return@repeat
            val pos = offset(unit, spawn.x + random(spawn.randomX), spawn.y + random(spawn.randomY), spawn.relative)
            val angle = (if (spawn.zero) 0.0 else unit.heading) + spawn.dir + random(spawn.randomDir)
            if (PlayableZoneRuntime.isPositionPlayable(pos, input.map))
                UnitRegistration.spawnModUnit(state, input, owner, spawn.type, pos, angle)
        }
    }

    private fun waypoint(unit: MutableUnit, action: ModAction, point: Position?) {
        if (action.clear || action.clearActive || action.waypoint?.prepend == true) {
            state.movePlanning.cancel(unit.unitId)
            state.pendingFlowStart.remove(unit.unitId)
            unit.cancelRoute(clearRequested = true)
            unit.attackCommand = null
            if (action.clear) unit.taskQueue = UnitTaskQueue()
            else if (action.clearActive && unit.taskQueue.size > 0) unit.taskQueue = unit.taskQueue.pop()
        }
        val wp = action.waypoint ?: return
        val target = eval(unit, wp.target) as? MutableUnit
        if (wp.target != null && target?.alive != true) return
        val kind = when (wp.kind) {
            "attackmove" -> UnitTaskKind.ATTACK_MOVE
            "follow" -> UnitTaskKind.GUARD
            "loadinto" -> UnitTaskKind.LOAD_INTO
            else -> UnitTaskKind.valueOf(wp.kind.uppercase())
        }
        val location = if (wp.usePoint) point ?: return else target?.position ?: offset(unit, wp.x, wp.y, wp.relative)
        if (!PlayableZoneRuntime.isPositionPlayable(location, input.map)) return
        val march = kind.isPointMarch || kind == UnitTaskKind.PATROL
        val task = UnitTask(kind, "mod/" + unit.unitId + "/" + action.name, if (march) location else null,
            if (march) null else target?.unitId, queuedPendingStart = kind.isPointMarch)
        unit.taskQueue = if (wp.prepend) unit.taskQueue.tasks.fold(UnitTaskQueue().append(task)) { q, t -> q.append(t) }
        else unit.taskQueue.append(task)
    }
}

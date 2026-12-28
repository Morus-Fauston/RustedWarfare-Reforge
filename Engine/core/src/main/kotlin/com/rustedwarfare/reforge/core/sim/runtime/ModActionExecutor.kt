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

    private fun eval(unit: MutableUnit, node: LogicNode?) = node?.let {
        LogicBooleanEvaluator(state, input, unit, source, bus.takeIf { context != null }).evaluate(it)
    }

    fun lock(unit: MutableUnit, action: ModAction) = action.locks.firstOrNull { eval(unit, it.condition) == true }

    fun visible(unit: MutableUnit, action: ModAction) = !action.hidden && eval(unit, action.visible) != false
    fun triggered(unit: MutableUnit, action: ModAction) = eval(unit, action.trigger) == true
    fun available(unit: MutableUnit, action: ModAction) =
        eval(unit, action.visible) != false && eval(unit, action.active) != false && lock(unit, action) == null &&
            affordable(unit, action.price)

    private fun affordable(unit: MutableUnit, price: Map<String, Double>) = price.all { (key, cost) ->
        val floor = unit.definition.customSchema.local[key]?.minimum ?: state.customResources[key]?.minimum ?: 0.0
        state.balance(unit, key) - cost >= maxOf(0.0, floor)
    }

    private fun set(unit: MutableUnit, key: String, value: Double) {
        require(value.isFinite())
        when (key) {
            "credits" -> state.productionLedger = state.productionLedger?.setModCredits(unit.ownerPlayerId, value)
            "hp" -> if (unit.alive && unit.health != null) {
                unit.health = value.coerceIn(0.0, checkNotNull(slots.maxHp(unit)))
                if (!unit.alive) {
                    if (unit.definition.rules?.immortal == true) unit.health = Double.MIN_VALUE
                    else checkNotNull(context).combat.processDeath(unit)
                }
            }
            "energy" -> unit.energy = value.toFloat().coerceIn(0f, unit.definition.energyCapacity)
            "shield" -> unit.shield = value.toFloat().coerceIn(0f,
                slots.overlay(unit)?.stats?.maxShield?.toFloat() ?: unit.definition.shield?.maximum ?: 0f)
            "ammo" -> if (unit.usesOrdnance()) unit.ordnance = unit.ordnance.copy(ammo = value.toInt().coerceAtLeast(0))
                else slots.edit(unit).progress.ammo = value.coerceAtLeast(0.0)
            "setFlag", "unsetFlag" -> {
                val progress = slots.edit(unit).progress
                val bit = 1 shl value.toInt()
                progress.flags = if (key == "setFlag") progress.flags or bit else progress.flags and bit.inv()
            }
            else -> when (key) {
                in unit.definition.customSchema.local -> slots.setLocal(unit, key, value)
                in state.customResources -> state.setGlobal(unit.ownerPlayerId, key, value)
            }
        }
    }

    fun reward(unit: MutableUnit, amounts: Map<String,Double>) {
        for ((key,value) in amounts) set(unit,key,state.balance(unit,key) + value)
    }

    // Bill the cumulative share, so the last slice absorbs all remaining rounding error.
    fun advanceCost(unit: MutableUnit, action: ModAction, time: Double, delta: Double): Boolean {
        if (action.stream.isEmpty()) return true
        val duration = action.buildTime
        fun accrued(key: String, total: Double, remaining: Double): Double {
            if (remaining <= 0) return total
            val fraction = (1.0 - remaining / duration).coerceIn(0.0,1.0)
            val amount = total * fraction
            return if (key == "credits" && state.productionLedger?.preciseBalances == null ||
                key == "ammo" && unit.usesOrdnance()) StrictMath.ceil(amount) else amount
        }
        val finishing = time <= delta
        if (finishing && !affordable(unit,action.price)) return false
        val after = linkedMapOf<String,Double>()
        for ((key,total) in action.stream) {
            val before = state.balance(unit,key)
            val floor = maxOf(0.0,unit.definition.customSchema.local[key]?.minimum ?: state.customResources[key]?.minimum ?: 0.0)
            val required = floor + if (finishing) action.price[key] ?: 0.0 else 0.0
            val prior = if (duration == 0.0) 0.0 else accrued(key,total,time)
            val next = accrued(key,total,time-delta)
            // Reconstruct funds before earlier slices at the storage precision of the wallet.
            val funds = before + prior
            val available = if (key == "energy" || key == "shield") funds.toFloat().toDouble() else funds
            if (available < next + required) return false
            after[key] = maxOf(required,available - next)
        }
        for ((key,value) in after) set(unit,key,value)
        return true
    }

    fun cancelCost(unit: MutableUnit, action: ModAction, order: ModOrder) {
        if (action.buildTime <= 0.0 || order.time >= action.buildTime) return
        // Unstarted slices have not been withdrawn. Return any prepaid fraction of an indivisible resource.
        for ((key,cost) in action.stream) {
            if (key == "credits" && state.productionLedger?.preciseBalances == null || key == "ammo" && unit.usesOrdnance()) {
                val used = (1.0 - order.time / action.buildTime) * cost
                val refund = StrictMath.ceil(used) - StrictMath.floor(used)
                if (refund > 0) set(unit,key,state.balance(unit,key) + refund)
            }
        }
    }

    private fun apply(unit: MutableUnit, changes: List<ModAssignment>, replace: Boolean = false, scale: Double = 1.0) {
        for (item in changes) {
            val key = item.key
            val amount = eval(unit, item.value) as Double
            val next = if (key == "setFlag" || key == "unsetFlag" || replace) amount else state.balance(unit, key) + amount * scale
            set(unit, key, next)
        }
    }

    fun update(unit: MutableUnit, delta: Double) {
        val rules = unit.definition.rules ?: return
        val data = slots.edit(unit)
        val progress = data.progress
        progress.age += delta
        if (rules.memory.isNotEmpty()) {
            progress.memoryTime += delta
            if (progress.memoryTime >= rules.rate) {
                progress.memoryTime = if (rules.rate == 0.0) 0.0 else progress.memoryTime % rules.rate
                for (item in rules.memory) data.setMemory(unit.definition, item.key, value(unit, item, data))
            }
        }
        if (rules.generation.isNotEmpty()) {
            progress.generationTime += delta
            if (progress.generationTime >= rules.delay) {
                val count = StrictMath.floor(progress.generationTime / rules.delay) * rules.balances.rate
                progress.generationTime %= rules.delay
                if (eval(unit, rules.active) != false && (rules.free || rules.generation.all {
                    val amount = (it.value as LogicNode.Constant).value as Double
                    amount >= 0.0 || state.balance(unit, it.key) >= -amount * count
                })) apply(unit, rules.generation, scale = count)
            }
        }
    }

    private fun take(unit: MutableUnit, actor: ModActor, spec: ModTake, depth: Int) {
        val definition = unit.definition
        val query = LogicBooleanEvaluator(state, input, unit)
        val ref = eval(unit, spec.reference) as? MutableUnit
        val same = eval(unit, spec.sameTarget) as? MutableUnit
        val parent = unit.attachment?.parentId ?: unit.carriedBy
        val selected = state.units.values.asSequence().filter { other ->
            if (other === unit || !other.alive || other.reclaimed) return@filter false
            val direct = other === ref || spec.parent && parent == other.unitId ||
                spec.passengers && other.carriedBy == unit.unitId
            if (!direct && (spec.radius == null || !query.matches(unit.ownerPlayerId, other.ownerPlayerId, spec.team) ||
                    !query.visible(other) || StrictMath.hypot(unit.position.x - other.position.x,
                    unit.position.y - other.position.y) > spec.radius)) return@filter false
            if (spec.tags.isNotEmpty() && spec.tags.none { slots.hasTag(other, it) }) return@filter false
            if (spec.sameTarget != null && slots.overlay(other)?.customTarget1?.resolve(slots) !== same) return@filter false
            if (spec.exclude.isNotEmpty() && affordable(other, spec.exclude)) return@filter false
            if (spec.items.keys.any { it in definition.customSchema.local && it !in other.definition.customSchema.local })
                return@filter false
            !spec.all || affordable(other, spec.items)
        }.sortedBy { it.unitId }.take(spec.limit).toList()
        val data = slots.edit(unit)
        val first = selected.firstOrNull()?.let(slots::reference)
        if (spec.first) data.customTarget1 = first
        if (spec.second) data.customTarget2 = first
        val set = checkNotNull(definition.modActions)
        val prior = source
        for (other in selected) {
            if (!unit.alive || unit.definition !== definition || remaining <= 0) break
            if (!other.alive) continue
            if (!spec.search) for ((key, request) in spec.items) {
                val current = state.balance(other, key)
                val amount = if (spec.partial) minOf(current.coerceAtLeast(0.0), request) else request
                if (!spec.keep) set(other, key, current - amount)
                if (!spec.discard) set(unit, key, state.balance(unit, key) + amount)
            }
            source = other
            for (id in spec.each) {
                if (!unit.alive || unit.definition !== definition || remaining <= 0) break
                execute(unit, actor, set.actions.getValue(id), other.position, depth + 1)
            }
        }
        source = prior
        for (id in if (selected.isEmpty()) spec.none else spec.any) {
            if (!unit.alive || unit.definition !== definition || remaining <= 0) break
            execute(unit, actor, set.actions.getValue(id), depth = depth + 1)
        }
    }

    private fun compute(old: Double, op: String, amount: Double) = when (op) {
        "+=" -> old + amount
        "-=" -> old - amount
        "*=" -> old * amount
        "/=" -> com.rustedwarfare.reforge.core.content.internal.iniQuotient(old, amount)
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

    fun execute(unit: MutableUnit, actor: ModActor, action: ModAction, point: Position? = null, depth: Int = 0, streamed: Boolean = false) {
        if (depth >= 10 || slots[unit.slotIndex] !== unit) return
        if (depth == 0) remaining = 10000 else if (remaining-- <= 0) return
        val living = unit.alive
        if (action.name in actor.cooldown || eval(unit, action.condition) == false || eval(unit, action.active) == false ||
            lock(unit, action) != null || !affordable(unit, action.price)) return
        if (!streamed && action.stream.isNotEmpty() && !advanceCost(unit,action,action.buildTime,action.buildTime)) return
        if (action.cooldown > 0) actor.cooldown[action.name] = action.cooldown
        val form = unit.definition
        val fire = action.fire
        val destination = fire?.let { target(unit, it, point) ?: return }
        for ((key, cost) in action.price) set(unit, key, state.balance(unit, key) - cost)
        apply(unit, action.resources)
        apply(unit, action.set, replace = true)
        apply(unit, action.addLogic)
        if (action.scaled.isNotEmpty()) {
            val ai = input.players.any { it.playerId == unit.ownerPlayerId && it.control == PlayerControl.AI }
            val scale = if (ai) input.matchRulesContract?.incomeMultiplier?.toDouble() ?: 1.0 else 1.0
            apply(unit,action.scaled,scale=scale)
        }
        action.exchange?.let {
            val floor = unit.definition.customSchema.local[it.from]?.minimum ?: state.customResources[it.from]?.minimum ?: 0.0
            val amount = minOf(it.limit,(state.balance(unit,it.from) - maxOf(0.0,floor)).coerceAtLeast(0.0))
            val after = state.balance(unit,it.to) + amount * it.scale
            if (amount > 0 && after.isFinite()) {
                set(unit,it.from,state.balance(unit,it.from) - amount)
                set(unit,it.to,after)
            }
        }
        if (eval(unit, action.timer) == true) slots.edit(unit).timerStart = state.simulationTime
        action.take?.let { take(unit, actor, it, depth) }
        if (unit.alive) action.mounts?.let { change ->
            MountActions.apply(state,input,unit,change,{ size -> (births >= size).also { if (it) births -= size } },{ victim ->
                if (victim.health != null) victim.health = 0.0 else victim.destroyedWithoutHealth = true
                checkNotNull(context).combat.processDeath(victim)
            }) { child, key, amount -> set(child,key,state.balance(child,key) + amount) }
        }
        if (unit.definition !== form || unit.alive != living) return
        if (action.rotation != null) {
            val heading = eval(unit, action.rotation) as? Double
            if (heading != null && heading.isFinite()) unit.heading = ScreenPlane.normalize(heading)
        }
        if (action.height != null) {
            val height = eval(unit, action.height) as? Double
            if (height != null && height.toFloat().isFinite() &&
                com.rustedwarfare.reforge.core.navigation.UnitContact.canChangeHeight(
                    unit,height,state.spatialIndex,input.map,state.buildingTerrain)) {
                unit.height = height
                state.spatialIndex.relocate(unit)
            } else {
                val blocked = Event("movement-blocked",unit.unitId)
                if (blocked !in state.pendingEvents) state.pendingEvents += blocked
            }
        }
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
        if (fire != null && destination != null) repeat(fire.count) {
            if (births-- > 0) checkNotNull(context).combat.fireAtPoint(unit, fire.turret, fire.projectile, destination)
        }
        if (unit.alive) relocate(unit, action)
        if (unit.alive) waypoint(unit, action, point)
        val set = unit.definition.modActions ?: return
        val chain = eval(unit, action.chainGate) != false
        if (chain && depth < 9 && action.direct.isNotEmpty() && eval(unit, action.chainIf) != false) {
            val count = (eval(unit, action.repeat) as? Double)?.toInt()?.coerceIn(0, 10000) ?: 1
            chain@ for (i in 0 until count) for (name in action.direct) {
                if (remaining <= 0 || unit.definition.modActions !== set || living != unit.alive) break@chain
                execute(unit, actor, set.actions.getValue(name), point, depth + 1)
            }
        }
        if (!unit.alive || set !== unit.definition.modActions) return
        if (chain) for (name in action.queued) bus.enqueue(unit, actor, set.actions.getValue(name), point)
        if (action.convert != null) convert(unit, actor, action, data)
        if (action.delete) {
            if (unit.health != null) unit.health = 0.0 else unit.destroyedWithoutHealth = true
            checkNotNull(context).combat.processDeath(unit)
        }
    }

    private fun target(unit: MutableUnit, fire: ModFire, point: Position?): Position? {
        val reference = eval(unit, fire.target) as? MutableUnit
        val origin = if (fire.target == null) unit else reference ?: return null
        val pos = fire.offset?.let { offset(origin, it.first, it.second, true) } ?: if (fire.manual) point ?: return null else origin.position
        if (!input.map.validModPosition(pos) || fire.terrain?.let { !input.map.passable(pos, it) } == true)
            return null
        return pos
    }

    private fun relocate(unit: MutableUnit, action: ModAction) {
        val destination = (eval(unit, action.teleport) as? MutableUnit)?.position
        if (destination != null && input.map.validModPosition(destination) &&
            unit.carriedBy == null && unit.attachment == null) {
            CustomUnitActions.BlinkEffect.executeTeleport(state, unit, destination)
            state.landingOccupancy.update(unit)
        }
        val team = (eval(unit, action.team) as? Double)?.toInt() ?: return
        val owner = when (team) {
            -3, -1 -> NeutralSeats.PASSIVE_ID
            -2 -> NeutralSeats.HOSTILE_ID
            else -> input.players.getOrNull(team)?.playerId ?: return
        }
        if (unit.attachment == null && unit.carriedBy == null && unit.ownerPlayerId != owner)
            NeutralSeats.applyOwnerChangeInState(state, state, unit, owner, input.players, input, true)
    }

    private fun stat(unit: MutableUnit, data: UnitInstanceOverlay, item: ModAssignment) {
        val patch = data.patches["action"] ?: StatPatch()
        val amount = eval(unit, item.value) as Double
        fun change(old: Double) = compute(old, item.op, amount).coerceIn(0.0, 1e12)
        val next = when (item.key) {
            "maxattackrange" -> patch.copy(attackRange = change(patch.attackRange
                ?: unit.definition.combat?.attackRange ?: 0.0).coerceAtMost(1e9))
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
            "hp" -> patch.also {
                if (unit.alive) unit.health = unit.health?.let {
                    change(it).coerceAtLeast(if (unit.definition.rules?.immortal == true) Double.MIN_VALUE else 1.0)
                }
            }
            else -> patch.also { unit.shield = change(unit.shield.toDouble()).toFloat() }
        }
        data.patch("action", next)
    }

    private fun refresh(unit: MutableUnit, data: UnitInstanceOverlay) {
        unit.terrainSpeedMultiplier = data.stats.speed
        unit.combat?.rangeOverride = data.stats.attackRange
        slots.maxHp(unit)?.let { max -> unit.health = unit.health?.coerceAtMost(max) }
        unit.shield = unit.shield.coerceAtMost(data.stats.maxShield?.toFloat() ?: unit.definition.shield?.maximum ?: 0f)
    }

    private fun convert(unit: MutableUnit, actor: ModActor, action: ModAction, data: UnitInstanceOverlay) {
        val before = unit.definition
        val queue = unit.customActionState.queue
        val target = input.unitDefinitions.getValue(checkNotNull(action.convert))
        state.releaseMissingAccounts(unit,target)
        CustomUnitActions.convert(unit, target)
        state.reserveResources(unit)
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
                attackRange = p.attackRange.takeIf { "maxattackrange" in keep },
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

    fun spawn(unit: MutableUnit, spawn: ModSpawn) {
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
        fun distance(amount: Double) = if (wp.random) (bus.sample(input.combatContract?.worldSeed ?: 0) * 2.0 - 1.0) * amount else amount
        val location = if (wp.usePoint) point ?: return else target?.position ?: offset(unit, distance(wp.x), distance(wp.y), wp.relative)
        if (!PlayableZoneRuntime.isPositionPlayable(location, input.map)) return
        val march = kind.isPointMarch || kind == UnitTaskKind.PATROL
        val task = UnitTask(kind, "mod/" + unit.unitId + "/" + action.name, if (march) location else null,
            if (march) null else target?.unitId, queuedPendingStart = kind.isPointMarch, remainingModTime = wp.maxTime)
        unit.taskQueue = if (wp.prepend) unit.taskQueue.tasks.fold(UnitTaskQueue().append(task)) { q, t -> q.append(t) }
        else unit.taskQueue.append(task)
    }
}

package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.sim.script.TriggerKind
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
    private val impactRuntime: StepRuntimeAccess? = null,
) {
    var eventData: Map<String,UnitMemory> = emptyMap()
    var source: MutableUnit? = null
    private val slots = state.slots
    private var repeatIndex = 0
    private var remaining = 0
    private var births = 4096

    private fun eval(unit: MutableUnit, node: LogicNode?) = node?.let {
        LogicBooleanEvaluator(state, input, unit, source, bus.takeIf { context != null },eventData,repeatIndex).evaluate(it)
    }

    fun lock(unit: MutableUnit, action: ModAction) = action.locks.firstOrNull { eval(unit, it.condition) == true }

    fun visible(unit: MutableUnit, action: ModAction) = !action.hidden && eval(unit, action.visible) != false
    fun triggered(unit: MutableUnit, action: ModAction) = try {
        eval(unit, action.trigger) == true
    } catch (failure: com.rustedwarfare.reforge.core.content.internal.IndeterminateQuotient) {
        throw ModStatFailure(unit.typeId,action.name,failure,"autoTrigger")
    }
    fun available(unit: MutableUnit, action: ModAction) =
        action.allowedIn(input,unit) && eval(unit, action.visible) != false && eval(unit, action.active) != false && lock(unit, action) == null &&
            affordable(unit, action.price)

    private fun affordable(unit: MutableUnit, price: Map<String, Double>) = price.all { (key, cost) ->
        val floor = unit.definition.customSchema.local[key]?.minimum ?: state.customResources[key]?.minimum ?: 0.0
        state.balance(unit, key) - cost >= maxOf(0.0, floor)
    }

    fun payShot(unit: MutableUnit, cost: Map<String,Double>, energy: Float, runtime: StepRuntimeAccess): Boolean {
        val flags = slots.overlay(unit)?.progress?.flags ?: 0
        for ((key,amount) in cost) {
            when (key) {
                "hasFlag","hasMissingFlag" -> if ((flags and (1 shl amount.toInt()) != 0) != (key == "hasFlag")) return false
                "setFlag","unsetFlag","@setFlag","@unsetFlag" -> continue
                else -> {
                    val remaining = state.balance(unit,key) - amount - if (key == "energy") energy else 0f
                    val minimum = unit.definition.customSchema.local[key]?.minimum ?: state.customResources[key]?.minimum ?: 0.0
                    if (!remaining.isFinite() || remaining < maxOf(0.0,minimum)) return false
                }
            }
        }
        for ((key,amount) in cost) when (key) {
            "hasFlag","hasMissingFlag" -> continue
            "@setFlag","@unsetFlag","setFlag","unsetFlag" -> set(unit,key,amount)
            else -> set(unit,key,state.balance(unit,key) - amount,runtime)
        }
        return true
    }

    private fun set(unit: MutableUnit, key: String, value: Double, runtime: StepRuntimeAccess? = impactRuntime) {
        require(value.isFinite())
        if ((key == "hp" || key == "shield") && slots.overlay(unit)?.invulnerable == true && value < state.balance(unit,key)) return
        when (key) {
            "credits" -> state.productionLedger = state.productionLedger?.setModCredits(unit.ownerPlayerId, value)
            "hp" -> if (unit.alive && unit.health != null) {
                val before = checkNotNull(unit.health)
                unit.health = value.coerceIn(0.0, checkNotNull(slots.maxHp(unit)))
                state.scriptEdges?.health(state, unit, before)
                if (!unit.alive) {
                    if (unit.definition.rules?.immortal == true) unit.health = Double.MIN_VALUE
                    else if (runtime != null) runtime.processDeath(unit) else checkNotNull(context).combat.processDeath(unit)
                }
            }
            "energy" -> unit.energy = value.toFloat().coerceIn(0f, unit.energyLimit)
            "shield" -> unit.shield = value.toFloat().coerceIn(0f,
                slots.overlay(unit)?.stats?.maxShield?.toFloat() ?: unit.definition.shield?.maximum ?: 0f)
            "ammo" -> {
                val before = state.balance(unit, "ammo").toInt()
                if (unit.usesOrdnance()) unit.ordnance = unit.ordnance.copy(ammo = value.toInt().coerceAtLeast(0))
                else slots.edit(unit).progress.ammo = value.coerceAtLeast(0.0)
                state.scriptEdges?.ammunition(state, unit, before)
            }
            "setFlag", "unsetFlag", "@setFlag", "@unsetFlag" -> {
                val progress = slots.edit(unit).progress
                val bit = if (key.startsWith('@')) value.toInt() else 1 shl value.toInt()
                progress.flags = if (key == "setFlag" || key == "@setFlag") progress.flags or bit else progress.flags and bit.inv()
            }
            else -> when (key) {
                in unit.definition.customSchema.local -> slots.setLocal(unit, key, value)
                in state.customResources -> state.setGlobal(unit.ownerPlayerId, key, value)
            }
        }
    }

    fun reward(unit: MutableUnit, amounts: Map<String,Double>) {
        for ((key,value) in amounts) grant(unit,key,value)
    }

    private fun grant(unit: MutableUnit, key: String, value: Double) {
        set(unit,key,if (key == "setFlag" || key == "unsetFlag" || key.startsWith("@")) value else state.balance(unit,key) + value)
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
            if (item.op == "fill") {
                val cap = when (key) {
                    "hp" -> slots.maxHp(unit)
                    "energy" -> unit.energyLimit.toDouble()
                    "shield" -> slots.overlay(unit)?.stats?.maxShield ?: unit.definition.shield?.maximum?.toDouble()
                    else -> (unit.definition.customSchema.local[key] ?: state.customResources[key])?.maximum
                }
                val limit = cap?.takeUnless { it == Double.MAX_VALUE } ?: maxOf(amount,state.balance(unit,key))
                set(unit,key,limit)
                continue
            }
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
                for (item in rules.memory) assign(unit,item,data)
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
            if (spec.restore) slots.maxHp(other)?.let { set(other,"hp",it) }
            if (!spec.search) for ((key, request) in spec.items) {
                val current = state.balance(other, key)
                val amount = if (key in spec.drain) current.coerceAtLeast(0.0) else if (spec.partial) minOf(current.coerceAtLeast(0.0), request) else request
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

    private fun assign(unit: MutableUnit, item: ModAssignment, data: UnitInstanceOverlay) {
        if (item.op == "clear") {
            data.memory.keys.removeAll { it.startsWith("${item.key}[") }
            return
        }
        val index = item.index?.let { (eval(unit,it) as Double).toInt() }
        if (index != null && index !in 0..10000) return
        val cell = if (index == null) item else item.copy(key="${item.key}[$index]", index=null)
        data.setMemory(unit.definition,cell.key,value(unit,cell,data))
    }

    private fun value(unit: MutableUnit, item: ModAssignment, data: UnitInstanceOverlay): UnitMemory {
        val result = eval(unit, item.value)
        return when (item.value.type) {
            LogicType.NUMBER -> UnitMemory.Number(compute((data.memory[item.key] as? UnitMemory.Number)?.value ?: 0.0,
                item.op, result as Double))
            LogicType.STRING -> UnitMemory.Text(result as String)
            LogicType.BOOLEAN -> UnitMemory.Flag(result as Boolean)
            LogicType.UNIT -> if (result is UnitMarker) UnitMemory.Marker(result) else UnitMemory.Target((result as? MutableUnit)?.takeIf { it.alive && slots[it.slotIndex] === it }?.let(slots::reference))
        }
    }

    fun complete(unit: MutableUnit, actor: ModActor): Boolean {
        if (!unit.alive) return false
        if (actor.ready) return true
        if (actor.constructing && unit.definition.rules?.construction?.die == true) {
            if (unit.health != null) unit.health = 0.0 else unit.destroyedWithoutHealth = true
            checkNotNull(context).combat.processDeath(unit)
            return false
        }
        actor.constructing = false
        actor.ready = true
        bus.emit(unit, "completeAndActive")
        return true
    }

    fun stepOrder(unit: MutableUnit, actor: ModActor, set: ModActionSet, action: ModAction,
                  order: ModOrder, delta: Double, restore: () -> Unit) {
        if (action.name in actor.cooldown) return
        val head = if (order.started) order else order.copy(started=true)
        val previous = source
        source = order.target?.let(state.units::get)
        try {
            if (!order.started) {
                actor.queue[0] = head
                for (name in action.control.start) {
                    execute(unit,actor,set.actions.getValue(name),order.point)
                    if (actor.queue.firstOrNull() !== head || !unit.alive || state.actionSet(unit,input) !== set) return
                }
            }
            if (!action.control.orient(unit,order.point,delta)) return
            val speed = if (action.control.normalSpeed) 1.0 else unit.effectiveStats?.extra?.get("nanofactoryspeed")
                ?: unit.definition.production?.speedMultiplier?.toDouble() ?: 1.0
            val elapsed = delta * speed
            if (!advanceCost(unit,action,order.time,elapsed)) return
            if (order.time <= elapsed) {
                restore()
                actor.queue.removeFirst()
                execute(unit,actor,action,order.point,streamed=true)
                bus.emit(unit,"queuedUnitFinished",tags=action.control.tags)
            } else actor.queue[0] = head.copy(time=order.time-elapsed)
        } finally { source = previous }
    }

    fun execute(unit: MutableUnit, actor: ModActor, action: ModAction, point: Position? = null, depth: Int = 0, streamed: Boolean = false) {
        if (depth >= 10 || slots[unit.slotIndex] !== unit) return
        if (depth == 0) remaining = 10000 else if (remaining-- <= 0) return
        val living = unit.alive
        if (!action.allowedIn(input,unit) || action.name in actor.cooldown || eval(unit, action.condition) == false || eval(unit, action.active) == false ||
            lock(unit, action) != null || !affordable(unit, action.price)) return
        action.stop?.let { throw UnsafeModSpawn(unit.typeId,action.name,it) }
        if (!streamed && action.stream.isNotEmpty() && !advanceCost(unit,action,action.buildTime,action.buildTime)) return
        val control = action.control
        state.actionSet(unit,input)?.let { actor.coolDown(it,action) }
        if (control.clear || control.refund) {
            bus.revokeOrders(state,input,unit,control.refund)
            ModBuildOrders.clear(state,input,unit,control.refund)
        }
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
        action.take?.let {
            // The parent can clear an accumulator before each target updates it.
            for (item in action.memory) assign(unit,item,slots.edit(unit))
            take(unit, actor, it, depth)
        }
        if (unit.alive) action.mounts?.let { change ->
            MountActions.apply(state,input,unit,change,{ eval(unit,it).marker() },{ size -> (births >= size).also { if (it) births -= size } },{ victim ->
                if (victim.health != null) victim.health = 0.0 else victim.destroyedWithoutHealth = true
                checkNotNull(context).combat.processDeath(victim)
            }, ::grant)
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
        if (action.reset) {
            data.patch("action", null)
            data.invulnerable = false
        }
        if (action.invulnerable) data.invulnerable = true
        try {
            for (item in action.stats) stat(unit, data, item)
        } catch (failure: com.rustedwarfare.reforge.core.content.internal.IndeterminateQuotient) {
            throw ModStatFailure(unit.typeId,action.name,failure)
        }
        if (action.stats.isNotEmpty() || action.reset) refresh(unit, data)
        if (action.take == null) for (item in action.memory) assign(unit,item,data)
        for (array in control.shrink) data.compact(array,slots)
        if (control.resetTags) {
            data.tags.clear()
            data.tags.addAll(unit.definition.initialActionTags)
        }
        if (control.first != null) data.customTarget1 = (eval(unit,control.first) as? MutableUnit)?.let(slots::reference)
        if (control.second != null) data.customTarget2 = (eval(unit,control.second) as? MutableUnit)?.let(slots::reference)
        if (control.built != null) {
            val incomplete = unit.constructionProgress < 1f
            unit.constructionProgress = control.built
            if (incomplete && control.built >= 1) state.scriptEdges?.emit(TriggerKind.ON_UNIT_READY, state, unit)
            state.reserveResources(unit)
            if (control.built < 1) {
                actor.ready = false
                actor.constructing = true
            } else if (incomplete && !complete(unit,actor)) return
        }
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
        spawn(unit,action.spawns)
        if (fire != null && destination != null) repeat(fire.count) {
            if (births-- > 0) checkNotNull(context).combat.fireAtPoint(unit, fire.turret, fire.projectile, destination)
        }
        if (unit.alive) relocate(unit, action)
        if (unit.alive) waypoint(unit, actor, action, point, depth)
        if (unit.definition !== form || unit.alive != living) return
        val set = unit.definition.modActions ?: return
        val chain = eval(unit, action.chainGate) != false
        val previous = source
        val chained = if (chain) eval(unit,control.chainTarget) else null
        val other = chained as? MutableUnit
        val nextPoint = chained.marker()?.position ?: point
        if (control.chainTarget != null) source = other
        if (chain && depth < 9 && action.direct.isNotEmpty() && eval(unit, action.chainIf) != false) {
            val count = (eval(unit, action.repeat) as? Double)?.toInt()?.coerceIn(0, 10000) ?: 1
            chain@ for (i in 0 until count) for (name in action.direct) {
                if (remaining <= 0 || unit.definition.modActions !== set || living != unit.alive) break@chain
                val outer = repeatIndex
                repeatIndex = i
                execute(unit, actor, set.actions.getValue(name), nextPoint, depth + 1)
                repeatIndex = outer
            }
        }
        source = previous
        if (!unit.alive || set !== unit.definition.modActions) return
        if (chain) for (name in action.queued) bus.enqueue(state, input, unit, actor, set.actions.getValue(name), nextPoint,other?.unitId)
        if (action.convert != null) convert(unit, actor, action, data)
        if (action.delete) {
            if (unit.health != null) unit.health = 0.0 else unit.destroyedWithoutHealth = true
            checkNotNull(context).combat.processDeath(unit)
        }
    }

    private fun target(unit: MutableUnit, fire: ModFire, point: Position?): Position? {
        val origin = (if (fire.target == null) unit else eval(unit,fire.target)).marker() ?: return null
        val pos = fire.offset?.let { origin.offset(it.second,it.first,0.0,0.0,true).position }
            ?: if (fire.manual) point ?: return null else origin.position
        if (!input.map.validModPosition(pos) || fire.terrain?.let { !input.map.passable(pos, it) } == true)
            return null
        return pos
    }

    private fun relocate(unit: MutableUnit, action: ModAction) {
        val shift = action.control.offset
        if (shift.isNotEmpty() && unit.carriedBy == null && unit.attachment == null && unit.definition.building == null) {
            val map = state.buildingTerrain?.collisionMap ?: input.map
            val radius = unit.definition.radius
            val right = map.widthTiles.toDouble() * map.tileWidth - radius
            val bottom = map.heightTiles.toDouble() * map.tileHeight - radius
            if (right >= radius && bottom >= radius) {
                val dest = Position((unit.position.x + shift[0]).coerceIn(radius,right),
                    (unit.position.y + shift[1]).coerceIn(radius,bottom))
                if (map.passable(dest,unit.definition.movement.type) &&
                    MapBounds.containsHull(map,dest,unit.heading,unit.definition.movementCollision)) {
                    CustomUnitActions.BlinkEffect.executeTeleport(state, unit, dest)
                    val height = unit.height + (shift.getOrNull(2) ?: 0.0)
                    if (height.toFloat().isFinite() && com.rustedwarfare.reforge.core.navigation.UnitContact.canChangeHeight(
                            unit,height,state.spatialIndex,input.map,state.buildingTerrain)) unit.height = height
                    state.landingOccupancy.update(unit)
                    state.spatialIndex.relocate(unit)
                }
            }
        }
        val destination = eval(unit,action.teleport).marker()?.position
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
        fun change(old: Double): Double {
            val next = compute(old, item.op, amount).coerceIn(0.0, 1e12)
            return if (data.invulnerable && item.key in setOf("hp","maxhp","shield","maxshield")) maxOf(old,next) else next
        }
        val next = when (item.key) {
            "maxattackrange" -> patch.copy(attackRange = change(patch.attackRange
                ?: unit.definition.combat?.attackRange ?: 0.0).coerceAtMost(1e9))
            "maxhp" -> patch.copy(maxHp = change(patch.maxHp ?: unit.definition.maximumHealth ?: 1.0).coerceAtLeast(1.0))
            "maxshield" -> patch.copy(maxShield = change(patch.maxShield ?: unit.definition.shield?.maximum?.toDouble() ?: 0.0))
            "armour" -> patch.copy(armour = change(patch.armour ?: unit.definition.durability?.armor?.reduction ?: 0.0))
            "damage", "shootdamagemultiplier" -> patch.copy(damage = change(
                if (patch.extra.containsKey("damageOverride")) patch.damage else unit.definition.rules?.baseDamage ?: 1.0),
                extra = patch.extra + ("damageOverride" to 1.0))
            "firerate", "shootdelaymultiplier" -> patch.copy(fireRate = change(patch.fireRate))
            "movespeed" -> {
                val base = unit.definition.movement.moveSpeed
                patch.copy(speed = if (base > 0) change(patch.speed * base) / base else 0.0)
            }
            "fogofwarsightrange" -> patch.copy(sight = change((patch.sight ?: unit.definition.fogOfWarSightRange).toDouble()).toInt())
            "hp" -> patch.also {
                if (unit.alive) unit.health?.let { hp ->
                    unit.health = change(hp).coerceAtLeast(if (unit.definition.rules?.immortal == true) Double.MIN_VALUE else 1.0)
                    state.scriptEdges?.health(state, unit, hp)
                }
            }
            "shield" -> patch.also { unit.shield = change(unit.shield.toDouble()).toFloat() }
            "energy" -> patch.also { unit.energy = change(unit.energy.toDouble()).toFloat() }
            else -> {
                val base = unit.definition
                val old = patch.extra[item.key] ?: when (item.key) {
                    "maxturnspeed" -> base.movement.maxTurnSpeed
                    "nanofactoryspeed" -> base.production?.speedMultiplier?.toDouble() ?: 1.0
                    "nanorange" -> base.builder?.range?.toDouble() ?: 0.0
                    "targetheight" -> base.movement.flight?.targetHeight ?: base.movement.hover?.targetHeight ?: unit.height
                    "selfregenrate" -> base.selfRegenRate.toDouble()
                    "shieldregen" -> base.shield?.regeneration?.toDouble() ?: 0.0
                    "mass" -> base.mass ?: 1.0
                    "maxenergy" -> base.energyCapacity.toDouble()
                    else -> error("Unknown stat ${item.key}")
                }
                val signed = item.key in setOf("targetheight","selfregenrate","shieldregen")
                val next = if (signed) compute(old,item.op,amount).coerceIn(-1e12,1e12) else change(old)
                patch.copy(extra=patch.extra + (item.key to next))
            }
        }
        data.patch("action", next)
    }

    private fun refresh(unit: MutableUnit, data: UnitInstanceOverlay) {
        unit.bindInstanceStats(data)
        unit.energy = unit.energy.coerceAtMost(unit.energyLimit)
        slots.maxHp(unit)?.let { max -> unit.health = unit.health?.coerceAtMost(max) }
        unit.shield = unit.shield.coerceAtMost(data.stats.maxShield?.toFloat() ?: unit.definition.shield?.maximum ?: 0f)
    }

    private fun convert(unit: MutableUnit, actor: ModActor, action: ModAction, data: UnitInstanceOverlay) {
        val before = unit.definition
        val queue = unit.customActionState.queue
        val target = input.unitDefinitions.getValue(checkNotNull(action.convert))
        if (before.production != null && before.production != target.production)
            ModBuildOrders.refundRemovedProducts(state,input,unit,target.production?.unitTypeIds.orEmpty())
        state.releaseMissingAccounts(unit,target)
        CustomUnitActions.convert(unit, target)
        state.scriptEdges?.upgraded(state, unit, before.techLevel)
        data.convertedAt = state.simulationTime
        state.reserveResources(unit)
        if (before.id != target.id && unit.productionOrigin != null)
            unit.clearOriginsForFork(clearProduction = true, clearScout = false)
        state.productionLedger = CustomUnitActions.reconcilePostConversion(unit, before, input.unitDefinitions, queue,
            false, state.productionLedger)
        if (!action.keepTags) {
            data.tags.clear()
            data.tags.addAll(target.initialActionTags)
        }
        action.keepFields?.let { keep -> data.patch("action",data.patches["action"]?.keeping(keep)) }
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

    fun spawn(unit: MutableUnit, list: List<ModSpawn>, at: Position = unit.position, heading: Double = unit.heading) {
        var created = 0
        for (spawn in list) {
            val origin = eval(unit,spawn.origin)
            val marker = origin.marker()
            if (marker == null && spawn.origin != null) continue
            val adjusted = if (origin is UnitMarker && !spawn.neutral && !spawn.attacker && spawn.owner == null)
                spawn.copy(owner=origin.owner) else spawn
            created += spawnGroup(origin as? MutableUnit ?: unit,adjusted,marker?.position ?: at,marker?.heading ?: heading,created)
        }
    }

    private fun spawnGroup(unit: MutableUnit, spawn: ModSpawn, at: Position, heading: Double, created: Int): Int {
        val owner = when {
            spawn.neutral -> NeutralSeats.PASSIVE_ID
            spawn.attacker -> source?.ownerPlayerId ?: unit.ownerPlayerId
            spawn.owner != null -> NeutralSeats.normalizeOwnerId(spawn.owner)
            else -> unit.ownerPlayerId
        }
        if (!NeutralSeats.isDeclaredOrSystemOwner(owner, input.players)) return 0
        val seed = input.combatContract?.worldSeed ?: 0
        fun random(scale: Double) = if (scale == 0.0) 0.0 else (bus.sample(seed) * 2.0 - 1.0) * scale
        var count = 0
        repeat(spawn.count) {
            if (created + count >= spawn.limit || births-- <= 0) return count
            if (spawn.chance < 1 && bus.sample(seed) >= spawn.chance) return@repeat
            val x = spawn.x + random(spawn.randomX)
            val y = spawn.y + random(spawn.randomY)
            val rad = StrictMath.toRadians(if (spawn.relative) heading else 0.0)
            val point = MapBounds.clamp(input.map,Position(at.x + x * StrictMath.cos(rad) - y * StrictMath.sin(rad),
                at.y + y * StrictMath.cos(rad) + x * StrictMath.sin(rad)))
            val pos = if (!spawn.grid) point else Position(
                (StrictMath.floor(point.x / input.map.tileWidth) + .5) * input.map.tileWidth,
                (StrictMath.floor(point.y / input.map.tileHeight) + .5) * input.map.tileHeight)
            val angle = (if (spawn.zero) 0.0 else heading) + spawn.dir + random(spawn.randomDir)
            if (!PlayableZoneRuntime.isPositionPlayable(pos,input.map)) return@repeat
            val radius = input.unitDefinitions.getValue(spawn.type).radius
            if (spawn.skipOverlap && state.units.values.any { other ->
                other.alive && other.carriedBy == null && other.attachment == null &&
                    StrictMath.hypot(pos.x-other.position.x,pos.y-other.position.y) < radius + other.definition.radius
            }) return@repeat
            val child = UnitRegistration.spawnModUnit(state,input,owner,spawn.type,pos,angle,spawn.height) ?: return@repeat
            count++
            if (spawn.copyOrders) child.taskQueue = unit.taskQueue
            reward(child,spawn.rewards)
            if (spawn.transfer > 0) com.rustedwarfare.reforge.core.sim.units.Transport.transferCargo(state,input,unit,child,spawn.transfer)
        }
        return count
    }

    private fun waypoint(unit: MutableUnit, actor: ModActor, action: ModAction, point: Position?, depth: Int) {
        if (action.clear || action.clearActive || action.waypoint?.prepend == true) {
            state.movePlanning.cancel(unit.unitId)
            state.pendingFlowStart.remove(unit.unitId)
            unit.cancelRoute(clearRequested = true)
            unit.attackCommand = null
            if (action.clear) unit.taskQueue = UnitTaskQueue()
            else if (action.clearActive && unit.taskQueue.size > 0) unit.taskQueue = unit.taskQueue.pop()
        }
        val wp = action.waypoint ?: return
        val destination = if (wp.search != null) choose(unit,wp,wp.search) else eval(unit,wp.target)
        val target = destination as? MutableUnit
        fun distance(amount: Double) = if (wp.random) (bus.sample(input.combatContract?.worldSeed ?: 0) * 2.0 - 1.0) * amount else amount
        val location = when {
            wp.usePoint -> point
            destination is UnitMarker -> destination.position
            wp.target != null || wp.search != null -> target?.takeIf { it.alive }?.position
            else -> offset(unit, distance(wp.x), distance(wp.y), wp.relative)
        }
        val success = location != null && input.map.validModPosition(location) &&
            (wp.kind == "build" || wp.type == null || target?.typeId == wp.type) &&
            reachable(unit,wp,location) && (wp.maxTime == 0.0 || issue(unit,action.name,wp,location,target))
        val prior = source
        val set = unit.definition.modActions ?: return
        source = if (success) target else null
        for (name in if (success) wp.success else wp.failure) {
            if (unit.definition.modActions !== set || !unit.alive || remaining <= 0) break
            execute(unit,actor,set.actions.getValue(name),if (success) location else point,depth+1)
        }
        source = prior
    }

    private fun reachable(unit: MutableUnit, wp: ModWaypoint, point: Position): Boolean {
        if (!wp.reachable || unit.definition.movement.type == MovementType.AIR) return true
        val host = context ?: return false
        return !TacticalEngagementReachability(host).isDestinationDisconnected(unit,input.map,point)
    }

    private fun choose(unit: MutableUnit, wp: ModWaypoint, search: WaypointSearch): MutableUnit? {
        val query = LogicBooleanEvaluator(state,input,unit)
        val found = state.units.values.filter { other ->
            other !== unit && other.alive && !other.reclaimed && query.visible(other) &&
                query.matches(unit.ownerPlayerId,other.ownerPlayerId,search.team) &&
                (wp.kind == "build" || wp.type == null || wp.type == other.typeId) &&
                (search.tags.isEmpty() || search.tags.any { slots.hasTag(other,it) }) &&
                ScreenPlane.distanceSquared(unit.position,other.position) <= search.range * search.range &&
                reachable(unit,wp,other.position)
        }
        if (found.isEmpty()) return null
        if (!search.random) return found.minWith(compareBy<MutableUnit> { ScreenPlane.distanceSquared(unit.position,it.position) }
            .thenBy { it.unitId })
        val index = (bus.sample(input.combatContract?.worldSeed ?: 0) * found.size).toInt()
        return found.sortedBy { it.unitId }[index]
    }

    private fun issue(unit: MutableUnit, name: String, wp: ModWaypoint, pos: Position, target: MutableUnit?): Boolean {
        if (unit.taskQueue.size >= 29) return false
        val id = "mod/" + unit.unitId + "/" + name
        val kind = when (wp.kind) {
            "attackmove" -> UnitTaskKind.ATTACK_MOVE
            "follow" -> UnitTaskKind.GUARD
            "loadinto" -> UnitTaskKind.LOAD_INTO
            "loadup" -> UnitTaskKind.LOAD_UP
            "touchtarget" -> UnitTaskKind.MOVE
            "repair" -> UnitTaskKind.CONSTRUCT
            else -> UnitTaskKind.valueOf(wp.kind.uppercase())
        }
        val policy = unit.attachment?.slot?.policy
        if (policy != null && (kind.isPointMarch || kind == UnitTaskKind.PATROL)) {
            if (policy.detach) com.rustedwarfare.reforge.core.sim.units.UnitAttachments.detachMoving(state,unit)
            else if (!policy.keepMovement) return false
        }
        val tail = unit.taskQueue
        val task = when (kind) {
            UnitTaskKind.CONSTRUCT, UnitTaskKind.RECLAIM, UnitTaskKind.BUILD -> {
                val host = context ?: return false
                val owner = unit.ownerPlayerId
                val result = if (kind == UnitTaskKind.BUILD) {
                    bus.sample(input.combatContract?.worldSeed ?: 0)
                    val nonce = java.lang.Long.toHexString(unit.objectId ?: 0).padStart(16,'0') +
                        java.lang.Long.toHexString(bus.randomState).padStart(16,'0')
                    host.buildingWork.request(BuildAction(id,owner,unit.unitId,checkNotNull(wp.type),
                        pos,nonce,host.world,append=true),unit,input)
                } else {
                    val other = target?.unitId ?: return false
                    val work = if (kind == UnitTaskKind.RECLAIM) ReclaimUnitAction(id,owner,unit.unitId,other,host.world,append=true)
                        else RepairUnitAction(id,owner,unit.unitId,other,host.world,append=true)
                    host.buildingWork.requestTarget(work,unit,input,state.units,host.matchRules.visionFor(owner),slots)
                }
                if (result != null) return false
                unit.taskQueue.tasks.last().copy(remainingModTime=wp.maxTime)
            }
            else -> {
                val march = kind.isPointMarch || kind == UnitTaskKind.PATROL
                UnitTask(kind,id,if (march) pos else null,if (march && wp.kind != "touchtarget") null else target?.unitId,
                    queuedPendingStart = kind.isPointMarch,remainingModTime=wp.maxTime)
            }
        }
        unit.taskQueue = if (wp.prepend) tail.tasks.fold(UnitTaskQueue().append(task)) { q, t -> q.append(t) }
        else tail.append(task)
        return true
    }
}

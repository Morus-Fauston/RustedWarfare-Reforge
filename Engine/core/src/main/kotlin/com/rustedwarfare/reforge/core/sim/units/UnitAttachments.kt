package com.rustedwarfare.reforge.core.sim.units
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.sim.script.TriggerKind
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.AttachmentAutomaticAction
import com.rustedwarfare.reforge.core.content.AttachmentSlotDefinition
import com.rustedwarfare.reforge.core.content.AttachmentInstall
import com.rustedwarfare.reforge.core.content.AttachmentOffsetAction
import com.rustedwarfare.reforge.core.content.AttachmentRemoval
import com.rustedwarfare.reforge.core.content.AttachmentUpgrade
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.ModularSpiderRules
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

internal data class AttachmentBinding(val parentId: String, val slot: AttachmentSlotDefinition, val parentHeading: Double = 0.0,
    val keptOwner: String? = null, val cargo: Boolean = false, val heightOffset: Double = 0.0,
    val directionOffset: Double = 0.0, val explicitOwner: Boolean = false)

internal sealed interface AttachmentOrder {
    sealed interface Paid : AttachmentOrder {
        val name: String
        val cost: Long
    }
    data class Install(val action: AttachmentInstall) : Paid {
        override val name get() = action.action
        override val cost get() = action.cost
    }
    data class Upgrade(val action: AttachmentUpgrade, val remaining: Float) : Paid {
        override val name get() = action.action
        override val cost get() = action.cost
        val progress get() = (action.ticks - remaining) / action.ticks
    }
    data class Cancel(val action: AttachmentRemoval, val displacedUpgrade: Upgrade?) : AttachmentOrder
    data class Reclaim(val action: AttachmentRemoval, val remaining: Float) : AttachmentOrder
}

/** Initial creation and pose synchronization for real units attached to a chassis. */
internal object UnitAttachments {
    private const val AUTOMATIC_COOLDOWN = 60f
    const val UNIT_PREFIX = "attached:"
    const val OPENING_HEIGHT = 170.0
    private const val OPENING_FALL_SPEED = 1.5f
    private const val FALL_ACCELERATION = .03f

    fun initialize(
        state: StepState,
        input: Scenario,
        parent: MutableUnit,
        slotOverrides: Map<Int, String> = emptyMap(),
    ) {
        if (parent.exhibitionPedestal) return
        val layout = parent.definition.attachmentLayout ?: return
        if (layout.generic) {
            val bindings = LinkedHashMap(parent.attachmentIds)
            for (slot in layout.slots) {
                val existing = bindings[slot.number]
                if (existing != null) {
                    if (slot.policy?.incomplete == true && parent.constructionProgress >= 1f) {
                        val module = state.units.getValue(existing)
                        followConstruction(parent, module, state)
                        state.reserveResources(module)
                        if (module.alive && module.definition.attachmentLayout?.generic == true) initialize(state, input, module)
                    }
                    continue
                }
                if (slot.policy?.transported == true || slot.initialTypeId.equals("NONE", true) ||
                    parent.constructionProgress < 1f && slot.policy?.incomplete != true) continue
                val child = UnitRegistration.attached(state, input, parent, slot,
                    ownerOverride = if (slot.policy?.hostile == true) NeutralSeats.HOSTILE_ID else null)
                val grants = slot.policy?.grants.orEmpty()
                if (grants.isNotEmpty()) {
                    val bus = state.modBus ?: ModEventActionBus().also { state.modBus = it }
                    ModActionExecutor(state,input,bus).reward(child,grants)
                }
                if (slot.policy?.incomplete == true && parent.constructionProgress < 1f) {
                    child.constructionProgress = parent.constructionProgress
                    state.reserveResources(child)
                }
                synchronize(parent,child,slot,input.map, state)
                if (slot.policy?.keepTeam == true) child.attachment = child.attachment?.copy(keptOwner = child.ownerPlayerId)
                bindings[slot.number] = child.unitId
                initialize(state, input, child)
            }
            parent.attachmentIds = bindings
            return
        }
        if (parent.height > 1.0) {
            parent.openingFallSpeed = OPENING_FALL_SPEED
        }
        parent.attachmentIds = layout.slots.asReversed().associate { slot ->
            val overrideId = slotOverrides[slot.number]?.takeIf {
                input.unitDefinitions[it]?.attachmentModule != null
            } ?: slot.initialTypeId
            slot.number to UnitRegistration.attached(state, input, parent, slot, overrideId).unitId
        }
    }

    /** Both construction workers and assisting guards emit a completion event on the transition to ready. */
    fun commissionSites(state: StepState, input: Scenario) {
        val events = state.pendingEvents
        for (index in 0 until events.size) {
            val event = events[index]
            if (event.kind != "construction-completed" && event.kind != "construction-created") continue
            val site = state.units[event.unitId] ?: continue
            if (event.kind == "construction-completed" && site.alive && !site.reclaimed) {
                state.reserveResources(site)
                val receipt = state.buildingWork.payments[site.unitId]
                val worker = receipt?.workerId?.let(state.units::get)
                if (worker != null && worker.alive && !worker.reclaimed && worker.ownerPlayerId == receipt.owner &&
                    worker.typeId == receipt.workerType) state.rewardBuilder(input,worker,site.typeId)
            }
            if (site.alive && !site.reclaimed &&
                site.definition.attachmentLayout?.generic == true) initialize(state, input, site)
        }
    }

    fun advanceOpeningFall(parent: MutableUnit, delta: Float) {
        if (parent.openingFallSpeed == 0f) return
        parent.openingFallSpeed += FALL_ACCELERATION * delta
        val height = parent.height.toFloat() - parent.openingFallSpeed * delta
        parent.height = height.coerceAtLeast(0f).toDouble()
        if (height <= 1f) parent.openingFallSpeed = 0f
    }

    fun position(parent: MutableUnit, slot: AttachmentSlotDefinition): Position =
        position(parent.position, parent.heading, parent.attachmentOffsets[slot.number] ?: Position(slot.x, slot.y))

    private fun position(center: Position, heading: Double, offset: Position): Position {
        val forward = ScreenPlane.displacement(heading, offset.y)
        val right = ScreenPlane.displacement(heading + 90.0, offset.x)
        return Position(center.x + forward.x + right.x, center.y + forward.y + right.y)
    }

    private fun clearance(def: com.rustedwarfare.reforge.core.content.UnitDefinition): Double =
        when (val hull = def.movementCollision) {
            is com.rustedwarfare.reforge.core.content.MovementCollisionShape.Circle -> maxOf(hull.radius, def.radius)
            is com.rustedwarfare.reforge.core.content.MovementCollisionShape.Rectangle ->
                kotlin.math.hypot(hull.length, hull.width) * .5 + .000001
        }

    fun bounded(point: Position, def: com.rustedwarfare.reforge.core.content.UnitDefinition, map: MapDefinition): Position {
        val inset = clearance(def)
        val maxX = map.widthTiles.toDouble() * map.tileWidth - inset
        val maxY = map.heightTiles.toDouble() * map.tileHeight - inset
        return Position(point.x.coerceIn(inset, maxX), point.y.coerceIn(inset, maxY))
    }

    fun heading(parent: MutableUnit, slot: AttachmentSlotDefinition): Double =
        ScreenPlane.normalize(parent.heading + slot.idleHeading)

    private fun followConstruction(parent: MutableUnit, child: MutableUnit, world: StepState?) {
        val ready = BuildingWork.isReady(child)
        child.constructionProgress = parent.constructionProgress
        if (!ready && BuildingWork.isReady(child)) world?.scriptEdges?.emit(TriggerKind.ON_UNIT_READY, world, child)
    }

    fun synchronize(parent: MutableUnit, child: MutableUnit, slot: AttachmentSlotDefinition,
                    map: MapDefinition? = null, world: StepState? = null) {
        val policy = slot.policy
        if (policy?.incomplete == true) followConstruction(parent, child, world)
        val heading = when {
            policy == null -> heading(parent,slot)
            policy.lock || policy.reset && child.primaryCombatTargetId == null ->
                ScreenPlane.normalize(heading(parent,slot) + (child.attachment?.directionOffset ?: 0.0))
            policy.rotate -> ScreenPlane.normalize(child.heading +
                ScreenPlane.difference(parent.heading, child.attachment?.parentHeading ?: parent.heading))
            else -> child.heading
        }
        if (policy != null && child.attachment?.parentHeading != parent.heading)
            child.attachment = child.attachment?.copy(parentHeading = parent.heading)
        val turn = ScreenPlane.difference(heading, child.heading)
        val raw = position(parent, slot)
        child.position = if (policy != null && map != null) bounded(raw, child.definition, map) else raw
        child.heading = heading
        if (turn != 0.0) {
            val childSlots = child.namedWeaponSlots
            if (childSlots != null) {
                for (i in childSlots.indices) {
                    val state = childSlots[i]
                    state.turretHeading = ScreenPlane.normalize(state.turretHeading + turn)
                }
            } else {
                val state = child.combat
                if (state != null) {
                    state.turretHeading = ScreenPlane.normalize(state.turretHeading + turn)
                }
            }
        }
        child.height = parent.height + (policy?.height ?: 0.0) + (child.attachment?.heightOffset ?: 0.0)
    }

    private fun childId(parent: MutableUnit, number: Int): String = parent.attachmentIds.getValue(number)

    private fun radius(child: MutableUnit): Double =
        if (child.definition.attachmentModule?.empty == true) minOf(child.definition.radius, ModularSpiderRules.MOUNTED_RADIUS)
        else child.definition.radius

    private fun fits(map: MapDefinition, position: Position, radius: Double): Boolean =
        MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth, map.heightTiles.toDouble() * map.tileHeight,
            position, radius)

    fun containsChild(units: Map<String, MutableUnit>, child: MutableUnit, map: MapDefinition): Boolean {
        val binding = child.attachment
        val adjusted = binding != null && units[binding.parentId]?.attachmentOffsets?.containsKey(binding.slot.number) == true
        return if (adjusted) fits(map, child.position, radius(child))
        else Transport.containsPosition(child, map, child.position)
    }

    fun containsAdjustedSlots(units: Map<String, MutableUnit>, parent: MutableUnit, map: MapDefinition,
                              center: Position = parent.position, heading: Double = parent.heading): Boolean =
        parent.attachmentOffsets.all { (number, offset) ->
            fits(map, position(center, heading, offset), radius(units.getValue(childId(parent, number))))
        }

    fun synchronizeAdjustedChildren(units: Map<String, MutableUnit>, parent: MutableUnit, state: StepState) {
        for (number in parent.attachmentOffsets.keys) {
            val child = units.getValue(childId(parent, number))
            synchronize(parent, child, checkNotNull(child.attachment).slot, world = state)
        }
    }

    fun limitTranslation(units: Map<String, MutableUnit>, parent: MutableUnit, map: MapDefinition, requested: Position): Position {
        if (containsAdjustedSlots(units, parent, map, requested)) return requested
        val start = parent.position
        val dx = requested.x - start.x
        val dy = requested.y - start.y
        if (dx == 0.0 && dy == 0.0) return start
        val width = map.widthTiles.toDouble() * map.tileWidth
        val height = map.heightTiles.toDouble() * map.tileHeight
        var tMax = 1.0
        for ((number, offset) in parent.attachmentOffsets) {
            val r = radius(units.getValue(childId(parent, number)))
            val slotStart = position(start, parent.heading, offset)
            if (!fits(map, slotStart, r)) return start
            if (dx > 0.0) {
                tMax = minOf(tMax, ((width - r) - slotStart.x) / dx)
            } else if (dx < 0.0) {
                tMax = minOf(tMax, (r - slotStart.x) / dx)
            }
            if (dy > 0.0) {
                tMax = minOf(tMax, ((height - r) - slotStart.y) / dy)
            } else if (dy < 0.0) {
                tMax = minOf(tMax, (r - slotStart.y) / dy)
            }
            if (tMax <= 0.0) return start
        }
        var t = tMax.coerceIn(0.0, 1.0)
        var candidate = Position(start.x + dx * t, start.y + dy * t)
        val stepBack = maxOf(
            Math.ulp(t),
            4.0 * Math.ulp(maxOf(width, height)) / maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)),
        )
        var guard = 0
        while (!containsAdjustedSlots(units, parent, map, candidate) && t > 0.0 && guard < 8) {
            t = maxOf(0.0, t - stepBack)
            candidate = Position(start.x + dx * t, start.y + dy * t)
            guard++
        }
        return if (containsAdjustedSlots(units, parent, map, candidate)) candidate else start
    }

    fun limitTurn(units: Map<String, MutableUnit>, parent: MutableUnit, map: MapDefinition, from: Double, requested: Double): Double {
        if (from == requested || parent.attachmentOffsets.isEmpty()) return requested
        val width = map.widthTiles.toDouble() * map.tileWidth
        val height = map.heightTiles.toDouble() * map.tileHeight
        var legal = requested
        for ((number, offset) in parent.attachmentOffsets) {
            val radius = radius(units.getValue(childId(parent, number)))
            legal = RectangularTurn.pointWithinMap(parent.position, offset, radius, width, height, from, legal) { heading ->
                fits(map, position(parent.position, heading, offset), radius)
            }
        }
        return legal
    }

    fun adjustOffset(state: StepState, parent: MutableUnit, action: UnitAction,
                     offset: AttachmentOffsetAction, map: MapDefinition): SimulationError? {
        if (action.cancelQueued || action.target != null)
            return SimulationError("invalid-slot-action", "An attachment offset takes no target or cancellation")
        val child = state.units[childId(parent, offset.slot)]?.takeIf { it.alive && !it.reclaimed }
            ?: return SimulationError("attachment-slot-unavailable", "The attachment slot is unavailable")
        val relative = Position(offset.x, offset.y)
        val target = position(parent.position, parent.heading, relative)
        if (!fits(map, target, radius(child)))
            return SimulationError("attachment-outside-map", "The adjusted attachment would be outside the map")
        parent.attachmentOffsets = parent.attachmentOffsets + (offset.slot to relative)
        synchronize(parent, child, checkNotNull(child.attachment).slot, world = state)
        state.spatialIndex.relocate(child)
        return null
    }

    fun overview(state: StepState, parent: MutableUnit): AttachmentOverview? {
        val layout = parent.definition.attachmentLayout?.takeIf { !it.generic && parent.alive && !parent.reclaimed } ?: return null
        val slots = layout.slots.mapNotNull { slot ->
            val child = state.units[childId(parent, slot.number)] ?: return@mapNotNull null
            AttachmentSlotObservation(slot.number, child.unitId, child.typeId, child.constructionProgress)
        }
        return AttachmentOverview(parent.selectedAttachmentSlot, immutable(slots))
    }

    fun observe(state: StepState, parent: MutableUnit, overview: AttachmentOverview, time: Double): UnitActionsObservation {
        val actions = overview.slots.mapTo(mutableListOf()) { slot ->
            UnitActionObservation("selectSlot${slot.number}", null, null, 0, true)
        }
        checkNotNull(parent.definition.attachmentLayout).offsetActions.forEach { (name, offset) ->
            val available = state.units[childId(parent, offset.slot)]?.let { it.alive && !it.reclaimed } == true
            actions += UnitActionObservation(name, null, null, 0, available)
        }
        actions += UnitActionObservation("selectSlotBuild", null, null, 0, overview.selectedSlot != null)
        val child = overview.selectedSlot?.let { state.units[childId(parent, it)] }
        var ammo: Int? = null
        var online: Boolean? = null
        var queue: List<QueuedUnitActionObservation> = emptyList()
        parent.spiderBlink?.let { pending ->
            val progress = AttachmentBlink.progress(pending)
            actions += UnitActionObservation(AttachmentBlink.QUEUED, 0, progress, 0, false)
            queue = listOf(QueuedUnitActionObservation(AttachmentBlink.QUEUED, progress, pending.target))
        }
        if (child != null) {
            val profile = checkNotNull(child.definition.attachmentModule)
            val order = child.attachmentOrder
            val cooldown = kotlin.math.ceil(child.attachmentCooldown * 1000.0 / 60.0).toInt()
            val ready = order == null && cooldown == 0
            val balance = checkNotNull(state.productionLedger).balances.getValue(child.ownerPlayerId)
            val slotOrderIndex = queue.size
            if (child.definition.attachmentModule?.interception != null) {
                ammo = child.attachmentInterceptor.ammo
                online = !child.attachmentInterceptor.offline
                val offset = queue.size
                actions += AttachmentInterceptor.actions(child, balance).map { action ->
                    action.copy(queueIndex = action.queueIndex?.plus(offset))
                }
                queue += AttachmentInterceptor.queue(child)
            }
            if (child.definition.attachmentModule?.parentBlink != null) {
                val blink = child.blinkRequest
                val blinkCooldown = maxOf(cooldown, AttachmentBlink.cooldown(time, child))
                actions += UnitActionObservation(AttachmentBlink.REQUEST, queue.size.takeIf { blink != null },
                    0f.takeIf { blink != null }, blinkCooldown, blink == null && blinkCooldown == 0)
                if (blink != null) queue += QueuedUnitActionObservation(AttachmentBlink.REQUEST, 0f, blink)
            }
            for (install in profile.installs) {
                val queued = (order as? AttachmentOrder.Install)?.action == install
                actions += UnitActionObservation(install.action, slotOrderIndex.takeIf { queued }, 0f.takeIf { queued },
                    cooldown, ready && balance >= install.cost)
            }
            for (upgrade in profile.upgrades) {
                val queued = (order as? AttachmentOrder.Upgrade)?.takeIf { it.action == upgrade }
                actions += UnitActionObservation(upgrade.action, slotOrderIndex.takeIf { queued != null }, queued?.progress,
                    cooldown, ready && balance >= upgrade.cost)
            }
            if (!BuildingWork.isReady(child) && profile.cancel != null) {
                val available = cooldown == 0 && (order == null || order is AttachmentOrder.Upgrade)
                actions += UnitActionObservation("cancel", null, child.constructionProgress, cooldown, available)
            }
            if (BuildingWork.isReady(child) && profile.reclaim != null) {
                val queued = order as? AttachmentOrder.Reclaim
                val index = if (online == null) queue.size else queue.indexOfFirst { it.name == "reclaim" }
                actions += UnitActionObservation("reclaim", index.takeIf { queued != null },
                    queued?.let { 1f - it.remaining / it.action.ticks }, cooldown,
                    ready)
            }
            val queuedSlotOrder = when (order) {
                is AttachmentOrder.Install -> QueuedUnitActionObservation(order.name, 0f, null)
                is AttachmentOrder.Upgrade -> QueuedUnitActionObservation(order.name, order.progress, null)
                is AttachmentOrder.Reclaim -> if (online == null)
                    QueuedUnitActionObservation("reclaim", 1f - order.remaining / order.action.ticks, null) else null
                else -> null
            }
            if (queuedSlotOrder != null) queue += queuedSlotOrder
        }
        return UnitActionsObservation(immutable(actions), 0f, ammo, immutable(queue), online)
    }

    fun request(state: StepState, parent: MutableUnit, action: UnitAction, collision: MapDefinition): SimulationError? =
        request(state, parent, action, collision) { col, row -> collision.hoverBlocking.isBlocked(col, row) }

    fun request(
        state: StepState,
        parent: MutableUnit,
        action: UnitAction,
        map: MapDefinition,
        isHoverBlocked: (Int, Int) -> Boolean,
    ): SimulationError? {
        val layout = checkNotNull(parent.definition.attachmentLayout)
        if (layout.generic) return SimulationError("unknown-action", "No such attachment action")
        val name = action.actionName
        if (name == AttachmentBlink.QUEUED)
            return SimulationError("unit-action-not-cancellable", "The chassis Blink is internal and cannot be cancelled")
        if (name != AttachmentBlink.REQUEST && action.target != null)
            return SimulationError("invalid-target", "Slot controls take no ground target")
        if (name.startsWith("selectSlot")) {
            if (action.cancelQueued) return SimulationError("invalid-slot-action", "Selection cannot be cancelled")
            if (name == "selectSlotBuild") {
                parent.selectedAttachmentSlot = null
                return null
            }
            val selected = layout.slots.singleOrNull { name == "selectSlot${it.number}" }
                ?: return SimulationError("unknown-attachment-slot", "The chassis has no such slot")
            parent.selectedAttachmentSlot = selected.number
            return null
        }
        val selected = parent.selectedAttachmentSlot
            ?: return SimulationError("attachment-slot-required", "Select an attachment slot first")
        val child = state.units[childId(parent, selected)]?.takeIf { it.alive }
            ?: return SimulationError("attachment-slot-unavailable", "The selected slot is unavailable")
        val profile = checkNotNull(child.definition.attachmentModule)
        val order = child.attachmentOrder
        if (name == AttachmentBlink.REQUEST && child.definition.attachmentModule?.parentBlink != null)
            return AttachmentBlink.request(state.simulationTime, child, action, map, isHoverBlocked)
        if (child.definition.attachmentModule?.interception != null && AttachmentInterceptor.handles(name)) {
            return AttachmentInterceptor.request(state, child, name, action.cancelQueued)
        }
        if (action.cancelQueued) {
            when {
                order is AttachmentOrder.Paid && name == order.name -> refundPayment(state, child)
                order is AttachmentOrder.Reclaim && name == "reclaim" ->
                    child.attachmentInterceptor = child.attachmentInterceptor.copy(roundsAheadOfReclaim = 0)
                else -> return SimulationError("attachment-order-absent", "No matching cancellable slot order")
            }
            child.attachmentOrder = null
            return null
        }
        if (child.attachmentCooldown > 0f)
            return SimulationError("attachment-slot-cooldown", "The slot is cooling down")
        if (name == "cancel" && !BuildingWork.isReady(child) && profile.cancel != null &&
            (order == null || order is AttachmentOrder.Upgrade)) {
            child.attachmentOrder = AttachmentOrder.Cancel(profile.cancel, order)
            return null
        }
        if (order != null) return SimulationError("attachment-slot-busy", "The slot already has an order")
        val install = profile.installs.singleOrNull { it.action == name }
        val upgrade = profile.upgrades.singleOrNull { it.action == name }
        val next = when {
            install != null -> AttachmentOrder.Install(install)
            upgrade != null -> AttachmentOrder.Upgrade(upgrade, upgrade.ticks)
            name == "reclaim" && BuildingWork.isReady(child) && profile.reclaim != null ->
                AttachmentOrder.Reclaim(profile.reclaim, profile.reclaim.ticks)
            else -> return SimulationError("unsupported-attachment-action", "This action is unavailable for the selected slot")
        }
        if (next is AttachmentOrder.Paid) {
            state.productionLedger = checkNotNull(state.productionLedger).charge(child.ownerPlayerId, next.cost)
                ?: return SimulationError("insufficient-funds", "The slot requires ${next.cost} credits")
        }
        if (next is AttachmentOrder.Reclaim && child.definition.attachmentModule?.interception != null) {
            child.attachmentInterceptor = child.attachmentInterceptor.copy(
                roundsAheadOfReclaim = child.attachmentInterceptor.rounds.size)
        }
        child.attachmentOrder = next
        return null
    }

    fun advance(state: StepState, input: Scenario, parent: MutableUnit, child: MutableUnit, delta: Float) {
        child.attachmentCooldown = maxOf(0f, child.attachmentCooldown - delta)
        if (!BuildingWork.isReady(child)) {
            val rate = checkNotNull(child.definition.attachmentModule).selfBuildRate
            child.constructionProgress = minOf(1f, child.constructionProgress + rate * delta)
            if (BuildingWork.isReady(child)) state.scriptEdges?.emit(TriggerKind.ON_UNIT_READY, state, child)
            if (BuildingWork.isReady(child)) state.pendingEvents += Event("attachment-install-completed", child.unitId)
        }
        when (val order = child.attachmentOrder) {
            is AttachmentOrder.Install -> {
                convert(input, child, order.action.targetTypeId, 0f)
                completed(state, parent, child, "attachment-install-started")
            }
            is AttachmentOrder.Upgrade -> {
                if (!BuildingWork.isReady(child)) return
                if (order.remaining <= delta) {
                    val tech = child.definition.techLevel
                    convert(input, child, order.action.targetTypeId, child.constructionProgress)
                    state.scriptEdges?.upgraded(state, child, tech)
                    completed(state, parent, child, "attachment-upgrade-completed")
                } else child.attachmentOrder = order.copy(remaining = order.remaining - delta)
            }
            is AttachmentOrder.Reclaim -> {
                if (child.blinkRequest != null || child.attachmentInterceptor.switchPending ||
                    child.attachmentInterceptor.roundsAheadOfReclaim != 0) return
                if (order.remaining <= delta) remove(state, input, parent, child, order.action)
                else child.attachmentOrder = order.copy(remaining = order.remaining - delta)
            }
            is AttachmentOrder.Cancel, null -> Unit
        }
    }

    fun advanceAutomatic(state: StepState, input: Scenario, parent: MutableUnit, child: MutableUnit, delta: Float) {
        val action = child.definition.attachmentModule?.automaticAction ?: return
        child.attachmentAutomaticCooldown = maxOf(0f, child.attachmentAutomaticCooldown - delta)
        if (child.attachmentAutomaticCooldown > 0f) return
        child.attachmentAutomaticCooldown = AUTOMATIC_COOLDOWN
        when (action) {
            is AttachmentAutomaticAction.RestoreParentShield -> UnitShield.restoreFromAttachment(parent, action.amount)
            is AttachmentAutomaticAction.ConvertWhenBuilt -> {
                val reclaim = child.attachmentOrder as? AttachmentOrder.Reclaim
                convert(input, child, action.targetTypeId, child.constructionProgress)
                if (reclaim != null && child.definition.attachmentModule?.reclaim == reclaim.action) {
                    child.attachmentOrder = reclaim
                }
                completed(state, parent, child, "attachment-module-activated")
            }
        }
    }

    private fun remove(state: StepState, input: Scenario, parent: MutableUnit, child: MutableUnit, action: AttachmentRemoval) {
        if (child.definition.attachmentModule?.interception != null) AttachmentInterceptor.discardQueue(state, child)
        state.productionLedger = checkNotNull(state.productionLedger).refund(child.ownerPlayerId, action.refund)
        convert(input, child, action.targetTypeId, 1f)
        completed(state, parent, child, "attachment-slot-emptied")
    }

    private fun refundPayment(state: StepState, child: MutableUnit) {
        val paid = when (val order = child.attachmentOrder) {
            is AttachmentOrder.Paid -> order
            is AttachmentOrder.Cancel -> order.displacedUpgrade
            else -> null
        } ?: return
        state.productionLedger = checkNotNull(state.productionLedger).refund(child.ownerPlayerId, paid.cost)
    }

    private fun convert(input: Scenario, child: MutableUnit, targetTypeId: String, progress: Float) {
        val previousMaximum = checkNotNull(child.definition.maximumHealth)
        val fraction = (checkNotNull(child.health) / previousMaximum).coerceIn(0.0, 1.0)
        val previousWeapons = child.namedWeaponSlots
        val previousIndexByName = child.definition.combat?.weaponAssembly?.indexByName
        val next = input.unitDefinitions.getValue(targetTypeId)
        child.definition = next
        child.typeId = next.id
        child.blinkRequest = null
        child.pointDefense = next.pointDefense?.let { MutablePointDefense(it.initialEnergy, child.attachmentLaserExhausted) }
        child.health = maxOf(1.0, checkNotNull(next.maximumHealth) * fraction)
        child.constructionProgress = progress
        child.combat = next.combat?.let { MutableCombat(child.heading) }
        child.namedWeaponSlots = NamedWeaponRuntime.initialStates(next.combat, child.heading, child.combat)
        val currentWeapons = child.namedWeaponSlots
        if (previousWeapons != null && previousIndexByName != null && currentWeapons != null) {
            val assembly = checkNotNull(next.combat).weaponAssembly
            val slots = assembly.slots
            for (i in 0 until slots.size) {
                val mount = slots[i].definition
                val prevIdx = previousIndexByName[mount.name] ?: continue
                if (prevIdx !in previousWeapons.indices) continue
                val retained = previousWeapons[prevIdx]
                retained.cooldown = minOf(retained.cooldown, mount.shootDelay)
                retained.warmup = minOf(retained.warmup, mount.warmup)
                currentWeapons[i] = retained
            }
            child.combat = currentWeapons[0]
        } else child.clearWeaponTargets()
        child.attachmentOrder = null
    }

    private fun completed(state: StepState, parent: MutableUnit, child: MutableUnit, event: String) {
        val layout = checkNotNull(parent.definition.attachmentLayout)
        fun attached(slot: AttachmentSlotDefinition): MutableUnit? = state.units[childId(parent, slot.number)]
        parent.attachmentMoveSpeed = layout.slots.asSequence().mapNotNull { slot ->
            val module = attached(slot) ?: return@mapNotNull null
            module.definition.attachmentModule?.parentSpeed?.takeIf { !it.readyOnly || BuildingWork.isReady(module) }
        }.maxByOrNull { it.priority }?.maximum
        state.spatialIndex.relocate(child)
        state.pendingEvents += Event(event, child.unitId)
    }

    fun detachOnDeath(state: StepState, parent: MutableUnit, kill: (MutableUnit) -> Unit) {
        val bindings = parent.attachmentIds
        parent.attachmentIds = emptyMap()
        for (id in bindings.values) {
            val child = state.units[id] ?: continue
            val slot = child.attachment?.slot ?: continue
            release(state, parent, child, slot)
            state.attachedUnitIds.remove(id)
            if (child.alive && slot.policy?.keep != true) {
                child.health = 0.0
                kill(child)
            }
        }
    }

    private fun shared(state: StepState, input: Scenario, parent: MutableUnit, number: Int): MutableUnit? {
        val condition = parent.definition.mountActions[number] ?: return null
        if (!parent.alive || !BuildingWork.isReady(parent) || !condition.test(state, input, parent)) return null
        val child = state.units[parent.attachmentIds[number]] ?: return null
        val relation = child.attachment ?: return null
        if (!child.alive || child.carriedBy != null || !BuildingWork.isReady(child) ||
            relation.parentId != parent.unitId || relation.slot.number != number ||
            child.worldId != parent.worldId || child.ownerPlayerId != parent.ownerPlayerId) return null
        return child
    }

    private fun moduleMenu(state: StepState, input: Scenario, unit: MutableUnit): UnitActionsObservation? {
        val queue = if (unit.definition.production != null) state.productionLedger?.actionQueue(unit.unitId) else null
        val own = CustomUnitActions.observe(unit, state.actionClock, input, queue ?: unit.customActionState.queue, state.simulationTime)
        return state.modMenu(unit, input, own)
    }

    private fun forwarded(number: Int, child: MutableUnit, name: String) =
        "mount/$number/${child.unitId.length}/${child.unitId}/$name"

    fun menu(state: StepState, input: Scenario, parent: MutableUnit, own: UnitActionsObservation?): UnitActionsObservation? {
        if (parent.definition.mountActions.isEmpty()) return own
        val extra = mutableListOf<UnitActionObservation>()
        for (number in parent.definition.mountActions.keys) {
            val child = shared(state, input, parent, number) ?: continue
            val menu = moduleMenu(state, input, child) ?: continue
            for (entry in menu.actions) extra += entry.copy(name = forwarded(number, child, entry.name),
                title = entry.title ?: entry.name)
        }
        if (extra.isEmpty()) return own
        val base = own ?: UnitActionsObservation(emptyList(), 0f)
        return base.copy(actions = immutable(base.actions + extra))
    }

    fun forward(state: StepState, input: Scenario, parent: MutableUnit, action: UnitAction,
                submit: (MutableUnit, UnitAction) -> ActionResult): ActionResult? {
        val number = action.actionName.substringAfter('/').substringBefore('/').toIntOrNull() ?: return null
        val child = shared(state, input, parent, number) ?: return null
        val prefix = forwarded(number, child, "")
        if (!action.actionName.startsWith(prefix)) return null
        val name = action.actionName.removePrefix(prefix)
        if (name.startsWith("mount/") || child.definition.modActions?.rules?.noOrders == true) return null
        val entry = moduleMenu(state, input, child)?.actions?.singleOrNull { it.name == name } ?: return null
        if (!action.cancelQueued && !entry.available) return null
        return submit(child, action.copy(unitId = child.unitId, actionName = name))
    }

    fun detachMoving(state: StepState, child: MutableUnit) {
        val binding = child.attachment ?: return
        if (binding.slot.policy?.detach != true) return
        val parent = state.units[binding.parentId] ?: return
        release(state, parent, child, binding.slot)
        state.attachedUnitIds.remove(child.unitId)
        state.spatialIndex.relocate(child)
    }

    fun settleTeams(state: StepState, input: Scenario) {
        if (state.attachedUnitIds.isEmpty()) return
        for (id in state.attachedUnitIds) {
            val child = state.units[id] ?: continue
            val binding = child.attachment ?: continue
            if (binding.slot.policy == null || !child.alive) continue
            val owner = binding.keptOwner ?: state.units[binding.parentId]?.ownerPlayerId ?: continue
            if (owner == child.ownerPlayerId) continue
            state.returnResources(child)
            child.ownerPlayerId = owner
            state.scriptEdges?.emit(TriggerKind.ON_UNIT_OWNER_CHANGED, state, child)
            state.modBus?.emit(child,"teamChanged")
            state.reserveResources(child)
            child.ownerTeamId = NeutralSeats.resolveTeamId(owner, input.players)
            child.ownerTeamResolved = true
            state.slots.updatePlayerIndex(child, input.players)
            child.clearWeaponTargets()
        }
    }

    fun disconnect(state: StepState, child: MutableUnit) {
        val binding = child.attachment ?: return
        if (binding.slot.policy == null) return
        val parent = state.units[binding.parentId] ?: return
        release(state, parent, child, binding.slot)
        state.attachedUnitIds.remove(child.unitId)
        child.height = parent.height
        state.spatialIndex.relocate(child)
    }

    private fun release(state: StepState, parent: MutableUnit, child: MutableUnit, slot: AttachmentSlotDefinition) {
        state.modBus?.emit(parent,"attachmentRemoved",child)
        child.attachment = null
        parent.attachmentIds = parent.attachmentIds - slot.number
        if (child.carriedBy == parent.unitId) {
            state.modBus?.emit(parent,"transportUnloadedOrRemovedUnit",child)
            child.carriedBy = null
            state.scriptEdges?.emit(TriggerKind.ON_UNIT_UNLOADED, state, child, parent)
            parent.transportState?.let { cargo ->
                parent.transportState = cargo.copy(passengerIds = immutable(cargo.passengerIds - child.unitId))
            }
        }
    }

    fun boarded(state: StepState, id: String, input: Scenario) {
        val passenger = state.units[id] ?: return
        val parent = passenger.carriedBy?.let(state.units::get) ?: return
        state.scriptEdges?.emit(TriggerKind.ON_UNIT_LOADED, state, passenger, parent)
        if (NeutralSeats.isPassive(parent.ownerPlayerId) && parent.definition.transportSettings?.takeTeam == true)
            NeutralSeats.applyOwnerChangeInState(state,state,parent,passenger.ownerPlayerId,input.players,input,true)
        if (parent.definition.transportSettings?.keepWaypoints == true) {
            val head = passenger.headTask
            if (head != null && head.kind.isPointMarch)
                passenger.taskQueue = passenger.taskQueue.replaceHead(head.copy(queuedPendingStart=true))
            passenger.cancelRoute(clearRequested=true)
        }
        bindCargo(state, parent, input.map)
        state.modBus?.emit(parent,"transportingNewUnit",passenger)
        state.modBus?.emit(passenger,"enteredTransport",parent)
        state.spatialIndex.relocate(passenger)
    }

    fun bindCargo(state: StepState, parent: MutableUnit, map: MapDefinition) {
        val slots = parent.definition.attachmentLayout?.takeIf { it.generic }?.slots ?: return
        for (slot in slots) {
            if (slot.policy?.transported != true && slot.policy?.fillVacancy != true) continue
            val previous = parent.attachmentIds[slot.number]?.let(state.units::get)
            if (previous != null) {
                if (previous.attachment?.cargo != true || previous.carriedBy == parent.unitId) continue
                release(state, parent, previous, slot)
                state.attachedUnitIds.remove(previous.unitId)
            }
            val cargo = parent.transportState?.passengerIds.orEmpty().firstNotNullOfOrNull { id ->
                state.units[id]?.takeIf { it.alive && it.attachment == null && it.carriedBy == parent.unitId }
            } ?: continue
            cargo.attachment = AttachmentBinding(parent.unitId, slot, parent.heading,
                cargo.ownerPlayerId.takeIf { Transport.keepOwner(parent) },cargo=true)
            parent.attachmentIds = parent.attachmentIds + (slot.number to cargo.unitId)
            state.attachedUnitIds.add(cargo.unitId)
            synchronize(parent, cargo, slot, map, state)
            state.spatialIndex.relocate(cargo)
        }
    }

    fun settleLifecycle(state: StepState, input: Scenario) {
        if (state.attachedUnitIds.isEmpty()) return
        val iter = state.attachedUnitIds.iterator()
        while (iter.hasNext()) {
            val childId = iter.next()
            val child = state.units[childId]
            if (child == null) {
                iter.remove()
                continue
            }
            val binding = child.attachment
            if (binding == null) {
                iter.remove()
                continue
            }
            val parent = state.units[binding.parentId]
            if (binding.slot.policy != null) {
                if (parent == null || !parent.alive || parent.reclaimed || !child.alive ||
                    binding.cargo && child.carriedBy != parent.unitId) {
                    if (parent != null) release(state, parent, child, binding.slot) else child.attachment = null
                    iter.remove()
                } else {
                    synchronize(parent, child, binding.slot, input.map, state)
                    state.spatialIndex.relocate(child)
                }
                continue
            }
            val cancel = child.attachmentOrder as? AttachmentOrder.Cancel
            val health = checkNotNull(child.health)
            if (health >= 1.0) child.sandboxPreservesPositiveAttachmentHealth = false
            if (parent == null || !parent.alive || parent.reclaimed) {
                refundPayment(state, child)
                AttachmentInterceptor.discardQueue(state, child)
                child.reclaimed = true
                state.hasVisibilityMetadataUnits = true
                state.spatialIndex.remove(child.unitId)
                state.missileTargets = state.missileTargets?.remove(child.unitId)
                state.pendingEvents += Event("attachment-removed", child.unitId)
            } else if (health < 1.0 && (health == 0.0 || !child.sandboxPreservesPositiveAttachmentHealth) &&
                child.definition.attachmentModule?.empty == false
            ) {
                refundPayment(state, child)
                AttachmentInterceptor.discardQueue(state, child)
                convert(input, child, binding.slot.initialTypeId, 1f)
                completed(state, parent, child, "attachment-slot-destroyed")
            } else if (cancel != null) {
                refundPayment(state, child)
                remove(state, input, parent, child, cancel.action)
                child.attachmentCooldown = cancel.action.ticks
            }
            if (child.reclaimed) {
                state.releaseUnitSlot(child)
                state.units.remove(childId)
                iter.remove()
            }
        }
    }

    fun validateCandidateUnit(state: StepState, unit: MutableUnit) {
        val binding = unit.attachment
        if (binding != null) {
            val parent = state.units[binding.parentId]
            require(parent != null && parent.alive && !parent.reclaimed &&
                (if (binding.keptOwner != null) (binding.explicitOwner || binding.slot.policy?.keepTeam == true ||
                    binding.cargo && Transport.keepOwner(parent)) &&
                    binding.keptOwner == unit.ownerPlayerId
                 else parent.ownerPlayerId == unit.ownerPlayerId) &&
                binding.slot in checkNotNull(parent.definition.attachmentLayout).slots &&
                (if (binding.cargo) unit.carriedBy == parent.unitId else unit.carriedBy == null) &&
                (binding.slot.policy != null || unit.definition.attachmentModule != null) && unit.unitId == childId(parent, binding.slot.number))
            val defense = unit.attachmentInterceptor
            require(defense.ammo >= 0 && defense.ammo + defense.rounds.size <= 12 &&
                defense.rounds.all { it.isFinite() && it in 0f..<1f } &&
                defense.roundsAheadOfReclaim in 0..defense.rounds.size &&
                (defense.roundsAheadOfReclaim == 0 || unit.attachmentOrder is AttachmentOrder.Reclaim) &&
                (unit.definition.attachmentModule?.interception != null || defense.rounds.isEmpty() && !defense.switchPending))
            require(unit.blinkCooldownUntil.isFinite() && unit.blinkCooldownUntil >= 0.0 && unit.blinkRequest?.let {
                unit.definition.attachmentModule?.parentBlink != null && it.x.isFinite() && it.y.isFinite()
            } != false)
        } else require(unit.exhibitionPedestal || unit.definition.attachmentModule == null)
        unit.spiderBlink?.let { pending ->
            require(unit.definition.attachmentLayout != null && pending.target.x.isFinite() && pending.target.y.isFinite() &&
                pending.duration in 1..36000 && pending.remaining in 1..pending.duration)
        }
        if (unit.alive && !unit.reclaimed && !unit.exhibitionPedestal) unit.definition.attachmentLayout?.let { layout ->
            require(layout.slots.all { slot ->
                if (slot.policy != null && slot.number !in unit.attachmentIds) return@all true
                state.units[childId(unit, slot.number)]?.attachment?.slot?.number == slot.number &&
                state.units[childId(unit, slot.number)]?.attachment?.parentId == unit.unitId })
        }
    }

    fun validateDefinitions(input: Scenario, skipCrossUnitGraph: Boolean = false): SimulationError? {
        if (!skipCrossUnitGraph) {
            if (input.unitDefinitions.values.any { definition ->
                    definition.attachmentLayout != null && !ModularSpiderRules.supportsChassis(definition)
                }) return SimulationError("unsupported-attachment-layout", "Expected a qualified attachment chassis")
            for (definition in input.unitDefinitions.values) {
                if (definition.attachmentModule != null && !ModularSpiderRules.supportsModule(definition)) {
                    return SimulationError("unsupported-attachment-module", "Expected a qualified attachment module")
                }
                if (ModularSpiderRules.missingReference(definition, input.unitDefinitions) != null) {
                    return SimulationError("bad-reference", "The attachment graph requires its qualified slot definitions")
                }
            }
        }
        val smallestSide = minOf(input.map.widthTiles.toDouble() * input.map.tileWidth, input.map.heightTiles.toDouble() * input.map.tileHeight)
        for (def in input.unitDefinitions.values) {
            for (slot in def.attachmentLayout?.slots.orEmpty()) {
                if (slot.policy == null || slot.policy.transported) continue
                val child = input.unitDefinitions[slot.initialTypeId] ?: continue
                if (clearance(child) * 2.0 > smallestSide)
                    return SimulationError("invalid-attachment-size", "Attachment cannot fit on this map")
            }
        }
        if (input.units.any { !it.exhibitionPedestal && input.unitDefinitions.getValue(it.typeId).attachmentModule != null }) {
            return SimulationError("invalid-spawn", "Attached modules are created only by their chassis")
        }
        if (input.units.any { spawn ->
                spawn.initialAttachmentOverrides.any { (_, modId) ->
                    input.unitDefinitions[modId]?.attachmentModule == null
                }
            }
        ) {
            return SimulationError("bad-reference", "Attachment slot override must reference a declared attachment module")
        }
        val births = input.units.sumOf { input.unitDefinitions.getValue(it.typeId).attachmentLayout?.slots?.size?.toLong() ?: 0L }
        val nextObjectId = input.combatContract?.nextObjectId ?: 1L
        if (births > 0 && nextObjectId > Long.MAX_VALUE - births - 1)
            return SimulationError("invalid-combat-contract", "Not enough object identities for the initial attachments")
        return null
    }
}

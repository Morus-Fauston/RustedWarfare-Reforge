package com.rustedwarfare.reforge.core.sim.units
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.sim.script.TriggerKind
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.economy.UnitRegistration

/** Immutable per-carrier value: candidate forks never share a mutable passenger container. */
internal data class TransportState(val passengerIds: List<String> = emptyList(),
    val unloading: Boolean = false, val unloadRemaining: Float = 0f, val motionGate: Boolean = true,
    val liquid: Boolean = false, val airCorpseLanded: Boolean = false)

internal data class TransportChange(val error: SimulationError? = null, val event: Event? = null,
    val approach: Position? = null, val boardedUnitId: String? = null)

/** Owns admission and both sides of the passenger relation. Callers never edit the manifest. */
internal object Transport {
    fun boundaryRadius(unit: MutableUnit): Double = UnitLocomotion.boundaryRadius(unit)

    /** Native placement can occupy the small negative strip that JVM f2i maps to cell zero. */
    fun containsPosition(unit: MutableUnit, map: MapDefinition, position: Position): Boolean =
        UnitLocomotion.containsPosition(unit, map, position)

    /** Adapt only the routing/vision query, never the native stored placement. */
    fun queryPosition(position: Position, nativePlacement: Boolean, map: MapDefinition): Position =
        UnitLocomotion.queryPosition(position, nativePlacement, map)

    fun queryPosition(unit: MutableUnit, map: MapDefinition, position: Position = unit.position): Position =
        UnitLocomotion.queryPosition(unit, map, position)

    fun supports(definition: UnitDefinition): Boolean {
        if (definition.transport == TransportProfile.AUTHORED)
            return definition.transportSettings?.isValid() == true && definition.maximumHealth != null &&
                (definition.transportSettings.native || definition.movement.type in setOf(MovementType.HOVER, MovementType.NONE) ||
                    definition.movement.type == MovementType.AIR &&
                    (RoleCompositionRules.usesRoles(definition) ||
                        (definition.className == "CustomUnitMetadata" &&
                            definition.rotor == null && definition.amphibiousJet == null)) &&
                    definition.movement.flight?.isValid() == true) &&
                definition.attachmentModule == null && definition.attachmentLayout?.generic != false
        if (definition.transportSettings != null) return false
        if (definition.transport == TransportProfile.NAUTILUS_SUBMERGED) return NautilusRules.supports(definition)
        return when (definition.transport) {
        TransportProfile.NATIVE_HOVERCRAFT -> definition.className == "NativeHovercraft" &&
            definition.radius == 15.0 && definition.displayRadius == 15.0 &&
            definition.movement == MovementProfile(MovementType.HOVER, .9, .03, .05, 1.4, .1, false, false,
                hover = HoverProfile(3.0, 1.5, 4.0, .1)) && definition.maximumHealth == 450.0 &&
            definition.build == BuildProfile(600L, .003f)
        TransportProfile.NATIVE_DROPSHIP -> definition.className == "NativeDropship" &&
            definition.radius == 20.0 && definition.displayRadius == 20.0 &&
            definition.movement == MovementProfile(MovementType.AIR, 2.3, .03, .05, 1.4, 0.0, false, false, .6) &&
            definition.maximumHealth == 500.0 && definition.build == BuildProfile(800L, .001f) && definition.shadowImagePath != null
        TransportProfile.NAUTILUS_SUBMERGED, TransportProfile.AUTHORED, null -> false
    } && definition.totalFrames == 1 && definition.imageScale == 1.0 && definition.fogOfWarSightRange == 15 &&
        definition.durability?.deadImagePath != null && definition.durability.maxDamagePerHit == null &&
        definition.transportSlots == 1 &&
        definition.combat == null && definition.building == null && definition.builder == null &&
        definition.construction == null && definition.production == null && definition.upgrades == null &&
        definition.income == null && definition.pointDefense == null && definition.deathExplosion == null &&
        definition.mech == null && definition.rotor == null && definition.fixedUnderwaterTarget == null &&
        definition.submarine == null && definition.amphibiousJet == null && definition.shield == null &&
        !definition.authoredWaterCombat && definition.directHitTargetKind == DirectHitTargetKind.ORDINARY
    }

    private fun space(carrier: MutableUnit, passenger: MutableUnit) =
        if (carrier.definition.transportSettings?.single == true) 1 else passenger.definition.transportSlots

    private fun eligible(settings: TransportSettings, def: UnitDefinition): Boolean {
        val type = def.movement.type
        if (type == MovementType.NONE || settings.blockAirWater && (type == MovementType.AIR || type == MovementType.WATER)) return false
        if (settings.movements.isNotEmpty() && type !in settings.movements) return false
        return settings.tags.isEmpty() || settings.tags.any { it in def.customSchema.tags || it in def.initialActionTags }
    }

    fun loadRequestedCargo(state: StepState, input: Scenario) {
        val events = state.pendingEvents
        var budget = 4096
        for (index in 0 until events.size) {
            val event = events[index]
            if (!event.kind.startsWith("mod-action:")) continue
            val carrier = state.units[event.unitId] ?: continue
            val settings = carrier.definition.transportSettings ?: continue
            if (!carrier.alive || settings.cargo.isEmpty()) continue
            val groups = settings.cargo[event.kind.removePrefix("mod-action:")] ?: continue
            for (group in groups) {
                val def = input.unitDefinitions.getValue(group.name)
                // Scripted cargo is created aboard. Pickup restrictions apply only to existing units.
                if (!(settings.native && def.nativeIni) && !eligible(settings, def)) continue
                for (i in 0 until group.count) {
                    val hold = carrier.transportState ?: break
                    val used = hold.passengerIds.sumOf { space(carrier, state.units.getValue(it)).toLong() }
                    val needed = if (settings.single) 1 else def.transportSlots
                    if (used + needed > settings.capacity) break
                    if (budget-- <= 0) return
                    val slot = AttachmentSlotDefinition(1, 0.0, 0.0, 0.0, def.id, MountPolicy())
                    val child = UnitRegistration.attached(state, input, carrier, slot)
                    child.attachment = null
                    state.attachedUnitIds.remove(child.unitId)
                    child.carriedBy = carrier.unitId
                    if (group.ammo != 0.0) ModActionExecutor(state,input,checkNotNull(state.modBus))
                        .reward(child,mapOf("ammo" to group.ammo))
                    if (group.setFlags != 0) {
                        val progress = state.slots.edit(child).progress
                        progress.flags = progress.flags or group.setFlags
                    }
                    carrier.transportState = hold.copy(passengerIds = immutable(hold.passengerIds + child.unitId))
                    UnitAttachments.initialize(state, input, child)
                    UnitAttachments.boarded(state, child.unitId, input)
                    events += Event("unit-loaded", child.unitId)
                }
            }
        }
    }

    fun transferCargo(state: StepState, input: Scenario, from: MutableUnit, to: MutableUnit, limit: Int) {
        val source = from.transportState ?: return
        if (to.transportState == null || !to.alive || to === from) return
        var remaining = limit
        for (id in source.passengerIds.asReversed()) {
            if (remaining == 0) break
            val passenger = state.units.getValue(id)
            if (!passenger.alive || passenger.carriedBy != from.unitId) continue
            val hold = checkNotNull(to.transportState)
            val used = hold.passengerIds.sumOf { space(to,state.units.getValue(it)).toLong() }
            if (used + space(to,passenger) > capacity(to)) continue
            if (!releaseNow(state,from,passenger,input.map,discard=true)) continue
            passenger.carriedBy = to.unitId
            passenger.transportExit = null
            passenger.position = to.position
            to.transportState = hold.copy(passengerIds = immutable(hold.passengerIds + id))
            UnitAttachments.boarded(state,id,input)
            remaining--
        }
    }

    private fun capacity(unit: MutableUnit): Int =
        unit.definition.transportSettings?.capacity ?: if (unit.definition.transport == TransportProfile.NAUTILUS_SUBMERGED) 3 else 4

    private fun unloadTicks(unit: MutableUnit): Float = unit.definition.transportSettings?.unloadTicks?.toFloat() ?: 30f

    private fun mayUnload(unit: MutableUnit, liquid: Boolean): Boolean = when (unit.definition.transportSettings?.unloadTerrain) {
        TransportUnloadTerrain.LAND -> !liquid
        TransportUnloadTerrain.LIQUID -> liquid
        TransportUnloadTerrain.EITHER -> true
        TransportUnloadTerrain.NEVER -> false
        null -> if (unit.definition.transport == TransportProfile.NAUTILUS_SUBMERGED)
            unit.definition.movement.type == MovementType.HOVER && liquid else !liquid
    }

    /** Internal creation bypasses ordinary load admission, while sharing the one owned manifest. */
    fun retainProduced(carrier: MutableUnit, passenger: MutableUnit) {
        check(carrier.definition.transport == TransportProfile.NAUTILUS_SUBMERGED && passenger.carriedBy == null)
        val state = checkNotNull(carrier.transportState)
        check(passenger.unitId !in state.passengerIds && passenger.producerId == carrier.unitId)
        carrier.transportState = state.copy(passengerIds = immutable(state.passengerIds + passenger.unitId))
        passenger.carriedBy = carrier.unitId
        passenger.factoryExitPhasing = false
    }

    /** Custom dA uses strict excess; normal load admission still checks the incoming cost. */
    fun allowsProductionCompletion(carrier: MutableUnit, units: Map<String, MutableUnit>): Boolean =
        carrier.definition.transport != TransportProfile.NAUTILUS_SUBMERGED ||
            checkNotNull(carrier.transportState).passengerIds.sumOf { units.getValue(it).definition.transportSlots.toLong() } <= 3L

    fun validate(units: Map<String, MutableUnit>) {
        var nested = false
        var carried: HashSet<String>? = null
        for (carrier in units.values) carrier.transportState?.let { state ->
            require(carrier.definition.transport != null && state.unloadRemaining.isFinite() &&
                state.unloadRemaining in 0f..unloadTicks(carrier))
            require(!carrier.reclaimed || state.passengerIds.isEmpty())
            val pIds = state.passengerIds
            if (pIds.isNotEmpty()) {
                val seen = carried ?: HashSet<String>(pIds.size * 2 + 4).also { carried = it }
                var slots = 0L
                for (i in 0 until pIds.size) {
                    val id = pIds[i]
                    val passenger = units.getValue(id)
                    require(seen.add(id) && passenger.carriedBy == carrier.unitId &&
                        (passenger.transportState == null || carrier.definition.transportSettings?.blockCarriers == false) &&
                        (passenger.ownerPlayerId == carrier.ownerPlayerId || keepOwner(carrier)) &&
                        passenger.definition.transportSlots >= 0)
                    if (passenger.transportState != null) nested = true
                    slots += space(carrier, passenger)
                }
                require(carrier.definition.transport == TransportProfile.NAUTILUS_SUBMERGED || slots <= capacity(carrier).toLong())
            }
        }
        if (nested) {
            // Each passenger has one parent. Removing rooted trees must leave no cycle.
            val remaining = HashSet(checkNotNull(carried))
            val todo = ArrayDeque<MutableUnit>()
            for (unit in units.values) if (unit.transportState != null && unit.carriedBy == null) todo.addLast(unit)
            while (todo.isNotEmpty()) {
                for (id in todo.removeFirst().transportState?.passengerIds.orEmpty()) {
                    require(remaining.remove(id))
                    val passenger = units.getValue(id)
                    if (passenger.transportState != null) todo.addLast(passenger)
                }
            }
            require(remaining.isEmpty()) { "Cyclic transport graph" }
        }
        for (passenger in units.values) {
            val inCarried = carried != null && passenger.unitId in checkNotNull(carried)
            require((passenger.carriedBy != null) == inCarried)
            passenger.transportExit?.let { require(it.previousCarrierId in units && it.remaining.isFinite() && it.remaining in 0f..45f) }
        }
    }

    fun refreshTerrain(unit: MutableUnit, map: MapDefinition) {
        unit.transportState = unit.transportState?.copy(liquid = liquid(unit, map))
    }

    private fun isSlowDeathFallAirTransport(unit: MutableUnit): Boolean =
        unit.definition.transport == TransportProfile.NATIVE_DROPSHIP ||
            (unit.definition.transport != null && unit.definition.movement.type == MovementType.AIR &&
                unit.definition.movement.flight?.slowDeathFall == true)

    private fun requiresLandingHeightToUnload(unit: MutableUnit): Boolean =
        unit.definition.transport == TransportProfile.NATIVE_DROPSHIP ||
            (unit.definition.transport != null && unit.definition.movement.type == MovementType.AIR &&
                unit.definition.movement.flight?.landWhenStationary == true)

    /** Shared air-transport death update; live transport height never runs on a corpse. */
    fun advanceCorpse(unit: MutableUnit, map: MapDefinition, delta: Double) {
        if (!isSlowDeathFallAirTransport(unit) || unit.waterSettled) return
        val state = checkNotNull(unit.transportState)
        val elapsed = delta.toFloat()
        if (unit.height > 0.0) {
            unit.sinkSpeed += .06f * elapsed
            unit.height = (unit.height.toFloat() - unit.sinkSpeed * elapsed).toDouble()
        } else if (!state.airCorpseLanded) {
            unit.transportState = state.copy(airCorpseLanded = true, liquid = liquid(unit, map))
            unit.sinkSpeed = 0f
        } else if (!state.liquid) {
            unit.height = 0.0
            unit.waterSettled = true
        } else if (unit.height > -10.0) {
            unit.sinkSpeed += .0008f * elapsed
            unit.height = (unit.height.toFloat() - unit.sinkSpeed * elapsed).toDouble()
        } else unit.waterSettled = true
        require(unit.sinkSpeed.isFinite() && unit.height.isFinite()) { "Air transport corpse must remain finite" }
    }

    /** Native removal invokes f(true) without the carrier's ordinary death callback. */
    fun onRemoved(unit: MutableUnit, units: Map<String, MutableUnit>, map: MapDefinition) =
        clearRelations(unit, units, map, deferCargo = false)

    fun onDeath(unit: MutableUnit, units: Map<String, MutableUnit>, map: MapDefinition, deferCargo: Boolean = false,
                world: StepState? = null, input: Scenario? = null) {
        val settings = unit.definition.transportSettings
        val kill = settings?.conditions?.kill?.test(checkNotNull(world),checkNotNull(input),unit) ?: (settings?.kill != false)
        clearRelations(unit, units, map, deferCargo,kill,world)
    }

    fun permitsUnload(unit: MutableUnit, state: StepState, input: Scenario) =
        unit.definition.transportSettings?.conditions?.unload?.test(state,input,unit) != false

    /** Native f(true): release relations and write cj's negative health, retaining passenger death processing. */
    private fun clearRelations(unit: MutableUnit, units: Map<String, MutableUnit>, map: MapDefinition, deferCargo: Boolean,
                               kill: Boolean = unit.definition.transportSettings?.kill != false, world: StepState? = null) {
        unit.carriedBy?.let { id ->
            val parent = units[id]
            parent?.transportState?.let { state ->
                parent.transportState = state.copy(passengerIds = immutable(state.passengerIds.filter { it != unit.unitId }))
            }
        }
        unit.carriedBy = null
        unit.transportExit = null
        if (deferCargo) return
        val state = unit.transportState ?: return
        val angle = unit.heading.toFloat() - 270f
        val position = Position((unit.position.x.toFloat() + GroundMath.cos(angle) * 9f).toDouble(),
            (unit.position.y.toFloat() + GroundMath.sin(angle) * 9f).toDouble())
        for (id in state.passengerIds) {
            val passenger = units.getValue(id)
            passenger.carriedBy = null
            passenger.position = position
            passenger.nativeTransportPlacement = !MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth,
                map.heightTiles.toDouble() * map.tileHeight, position, passenger.definition.radius)
            world?.modBus?.emit(unit,"transportUnloadedOrRemovedUnit",passenger)
            if (!kill) world?.scriptEdges?.emit(TriggerKind.ON_UNIT_UNLOADED, world, passenger, unit)
            if (kill) {
                passenger.health = -1.0
                passenger.deathPending = true
            } else {
                passenger.position = UnitAttachments.bounded(position, passenger.definition, map)
                passenger.nativeTransportPlacement = false
            }
        }
        unit.transportState = state.copy(passengerIds = emptyList(), unloading = false)
    }

    fun requestUnload(carrier: MutableUnit, unloading: Boolean, map: MapDefinition, permitted: Boolean = true): SimulationError? {
        val state = carrier.transportState ?: return SimulationError("not-carrier", "Unit has no transport capability")
        if (unloading) {
            if (carrier.definition.transportSettings?.option == false)
                return SimulationError("cannot-unload", "Manual unloading is disabled")
            if (carrier.definition.transport == TransportProfile.NAUTILUS_SUBMERGED && carrier.definition.movement.type != MovementType.HOVER)
                return SimulationError("cannot-unload", "This form retains its produced units")
            if (!permitted || state.unloading || state.passengerIds.isEmpty() || !mayUnload(carrier, liquid(carrier, map)))
                return SimulationError("cannot-unload", "Carrier cannot start unloading here")
            carrier.transportState = state.copy(unloading = true, unloadRemaining = unloadTicks(carrier))
        } else {
            if (!state.unloading) return SimulationError("not-unloading", "Carrier is not unloading")
            carrier.transportState = state.copy(unloading = false)
        }
        return null
    }

    fun recordMotionGate(unit: MutableUnit, hasNormalAim: Boolean) {
        unit.transportState = unit.transportState?.copy(motionGate = hasNormalAim)
    }

    fun advance(unit: MutableUnit, units: Map<String, MutableUnit>, map: MapDefinition, delta: Double,
                acceptsHeight: (Double) -> Boolean, permitted: Boolean = true, world: StepState): List<Event> {
        if (unit.nativeTransportPlacement && MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth,
                map.heightTiles.toDouble() * map.tileHeight, unit.position, unit.definition.radius))
            unit.nativeTransportPlacement = false
        unit.transportExit?.let {
            val remaining = maxOf(0f, it.remaining - delta.toFloat())
            unit.transportExit = if (remaining == 0f) null else it.copy(remaining = remaining)
        }
        var state = unit.transportState ?: return emptyList()
        val queuedUnloadAtHead = unit.headTask?.kind == UnitTaskKind.UNLOAD &&
            state.unloading &&
            unit.moveTarget == null
        val nautilus = unit.definition.transport == TransportProfile.NAUTILUS_SUBMERGED
        val events = mutableListOf<Event>()
        val stationary = unit.definition.transport == TransportProfile.AUTHORED &&
            UnitLocomotion.movement(unit).type == MovementType.NONE
        val canProgress = permitted && mayUnload(unit, liquid(unit, map)) && (nautilus || stationary || !state.motionGate)
        if (state.unloading && canProgress &&
            (!requiresLandingHeightToUnload(unit) || unit.height.toFloat() < 4f)) {
            state = state.copy(unloadRemaining = maxOf(0f, state.unloadRemaining - delta.toFloat()))
            if (state.unloadRemaining == 0f) {
                state = state.copy(unloadRemaining = unloadTicks(unit))
                val passenger = state.passengerIds.lastOrNull()?.let(units::getValue)
                if (passenger == null) state = state.copy(unloading = false)
                else {
                    val negativeSide = state.passengerIds.size % 2 == 0
                    val heading = ScreenPlane.normalize(if (nautilus) unit.heading else unit.heading - 180.0)
                    val point = if (passenger.attachment?.slot?.policy?.unloadHere == true) passenger.position
                    else landingPoint(unit, passenger, map, negativeSide) { candidate ->
                        UnitAttachments.containsAdjustedSlots(units, passenger, map, candidate, heading)
                    }
                    if (point == null) events += Event("unload-blocked", unit.unitId)
                    else {
                        // Commit relation and manifest together only after a candidate is legal.
                        state = state.copy(passengerIds = immutable(state.passengerIds.dropLast(1)))
                        passenger.carriedBy = null
                        passenger.position = point
                        passenger.nativeTransportPlacement = !MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth,
                            map.heightTiles.toDouble() * map.tileHeight, point, passenger.definition.radius)
                        passenger.heading = heading
                        if (nautilus || passenger.attachment?.slot?.policy?.transported == true) passenger.height = unit.height
                        UnitAttachments.synchronizeAdjustedChildren(units, passenger, world)
                        passenger.transportExit = TransportExitObservation(unit.unitId, 45f)
                        passenger.attackCommand = null
                        passenger.clearWeaponTargets()
                        passenger.cancelRoute()
                        if (unit.definition.transportSettings?.keepWaypoints != true || passenger.tasks.isEmpty()) {
                            val target = if (nautilus) {
                                val angle = unit.heading.toFloat() - 90f + if (negativeSide) -7f else 7f
                                Position((point.x.toFloat() + GroundMath.cos(angle) * 110f).toDouble(),
                                    (point.y.toFloat() + GroundMath.sin(angle) * 110f).toDouble())
                            } else if (unit.definition.transport == TransportProfile.NATIVE_DROPSHIP) {
                                val angle = unit.heading.toFloat() - 90f
                                Position((unit.position.x.toFloat() + GroundMath.cos(angle) * -66f).toDouble(),
                                    (unit.position.y.toFloat() + GroundMath.sin(angle) * -66f).toDouble())
                            } else {
                                val angle = passenger.heading.toFloat() - 90f + if (negativeSide) -9f else 9f
                                Position((point.x.toFloat() + GroundMath.cos(angle) * 70f).toDouble(),
                                    (point.y.toFloat() + GroundMath.sin(angle) * 70f).toDouble())
                            }
                            val exitActionId = "transport-exit:${unit.unitId}:${passenger.unitId}"
                            passenger.taskQueue = UnitTaskQueue().append(UnitTask(UnitTaskKind.MOVE, exitActionId, target))
                            passenger.updateNavigation {
                                it.bindCommandTarget(
                                    target = target,
                                    originMoveId = exitActionId,
                                    originAtStep = null,
                                    contract = MotionContract.pointMove(target),
                                )
                            }
                            passenger.adoptRoute(listOf(target), target, -1L)
                        }
                        if (state.passengerIds.isEmpty()) state = state.copy(unloading = false)
                        events += Event("unit-unloaded", passenger.unitId)
                    }
                }
            }
        }
        unit.transportState = state
        if (queuedUnloadAtHead && !state.unloading) {
            unit.taskQueue = unit.taskQueue.pop()
        }
        if (nautilus || unit.definition.transport == TransportProfile.AUTHORED) return events
        if (unit.definition.transport == TransportProfile.NATIVE_DROPSHIP) {
            var phase = unit.heightPhase.toFloat() + 2f * delta.toFloat()
            if (phase > 360f) phase -= 360f
            unit.heightPhase = phase.toDouble()
            val landing = (unit.tasks.isEmpty() || queuedUnloadAtHead) && !liquid(unit, map)
            val target = if (landing) 2f else 35f + GroundMath.sin(phase) * 1.5f
            val limit = (if (landing) .4f else .35f) * delta.toFloat()
            val height = unit.height.toFloat()
            val nextHeight = (if (height < target) minOf(target, height + limit) else maxOf(target, height - limit)).toDouble()
            if (acceptsHeight(nextHeight)) unit.height = nextHeight
            return events
        }
        var phase = unit.heightPhase.toFloat() + 4f * delta.toFloat()
        if (phase > 360f) phase -= 360f
        unit.heightPhase = phase.toDouble()
        val targetHeight = if (state.unloading) 0f else 3f + GroundMath.sin(phase) * 1.5f
        val height = unit.height.toFloat()
        val limit = .1f * delta.toFloat()
        unit.height = (if (height < targetHeight) minOf(targetHeight, height + limit) else maxOf(targetHeight, height - limit)).toDouble()
        return events
    }

    private fun liquid(unit: MutableUnit, map: MapDefinition) = map.isLiquid(
        (unit.position.x.toFloat() / map.tileWidth).toInt(), (unit.position.y.toFloat() / map.tileHeight).toInt())

    fun launch(state: StepState, unit: MutableUnit, target: MutableUnit, map: MapDefinition, limit: Int) {
        repeat(minOf(limit, unit.transportState?.passengerIds?.size ?: 0)) {
            val cargo = unit.transportState ?: return
            val passenger = cargo.passengerIds.lastOrNull()?.let(state.units::get) ?: return
            val at = landingPoint(unit, passenger, map, it % 2 == 0) { point ->
                containsPosition(passenger, map, point) &&
                    UnitAttachments.containsAdjustedSlots(state.units, passenger, map, point, unit.heading)
            } ?: return
            unit.transportState = cargo.copy(passengerIds = immutable(cargo.passengerIds.dropLast(1)), unloading = false)
            passenger.carriedBy = null
            state.modBus?.emit(unit,"transportUnloadedOrRemovedUnit",passenger)
            state.scriptEdges?.emit(TriggerKind.ON_UNIT_UNLOADED, state, passenger, unit)
            UnitAttachments.bindCargo(state, unit, map)
            passenger.position = at
            passenger.heading = unit.heading
            passenger.cancelRoute()
            passenger.clearWeaponTargets()
            passenger.transportExit = TransportExitObservation(unit.unitId, 45f)
            UnitAttachments.synchronizeAdjustedChildren(state.units, passenger, state)
            state.spatialIndex.relocate(passenger)
            if (passenger.definition.combat != null)
                passenger.attackCommand = ManualAttackCommand(target.unitId, "launch:${unit.unitId}:${passenger.unitId}", null)
            state.pendingEvents += Event("unit-unloaded", passenger.unitId)
        }
    }

    fun beginUnloading(carrier: MutableUnit) {
        val cargo = carrier.transportState ?: return
        if (!cargo.unloading && cargo.passengerIds.isNotEmpty())
            carrier.transportState = cargo.copy(unloading = true, unloadRemaining = unloadTicks(carrier))
    }

    fun releaseNow(state: StepState, carrier: MutableUnit, passenger: MutableUnit, map: MapDefinition,
                   at: Position? = null, discard: Boolean = false): Boolean {
        val point = when {
            discard || passenger.attachment?.slot?.policy?.unloadHere == true && at == null -> passenger.position
            at != null -> UnitAttachments.bounded(at,passenger.definition,map)
            else -> landingPoint(carrier,passenger,map,(carrier.transportState?.passengerIds?.size ?: 0) % 2 == 0) {
                UnitAttachments.containsAdjustedSlots(state.units,passenger,map,it,carrier.heading)
            } ?: return false
        }
        val carried = passenger.carriedBy == carrier.unitId
        if (passenger.attachment != null) UnitAttachments.disconnect(state, passenger)
        if (carried) {
            if (passenger.carriedBy != null) state.scriptEdges?.emit(TriggerKind.ON_UNIT_UNLOADED, state, passenger, carrier)
            if (passenger.carriedBy != null) state.modBus?.emit(carrier,"transportUnloadedOrRemovedUnit",passenger)
            val manifest = checkNotNull(carrier.transportState)
            val ids = manifest.passengerIds - passenger.unitId
            carrier.transportState = manifest.copy(passengerIds = immutable(ids), unloading = manifest.unloading && ids.isNotEmpty())
            passenger.carriedBy = null
            passenger.transportExit = TransportExitObservation(carrier.unitId,45f)
        }
        passenger.position = point
        passenger.nativeTransportPlacement = true
        state.hasVisibilityMetadataUnits = true
        UnitAttachments.synchronizeAdjustedChildren(state.units,passenger,state)
        state.spatialIndex.relocate(passenger)
        if (!discard) state.pendingEvents += Event("unit-unloaded",passenger.unitId)
        return true
    }

    private fun landingPoint(carrier: MutableUnit, passenger: MutableUnit, map: MapDefinition, negativeSide: Boolean,
                             acceptsPosition: (Position) -> Boolean): Position? {
        val rear = carrier.heading.toFloat() - 270f
        val side = if (negativeSide) -9f else 9f
        val x: Float
        val y: Float
        if (carrier.definition.transport == TransportProfile.NAUTILUS_SUBMERGED) {
            val angle = carrier.heading.toFloat() - 90f
            val customSide = if (negativeSide) -7f else 7f
            x = carrier.position.x.toFloat() + GroundMath.cos(angle) * 30f + GroundMath.cos(angle + 90f) * customSide
            y = carrier.position.y.toFloat() + GroundMath.sin(angle) * 30f + GroundMath.sin(angle + 90f) * customSide
        } else if (carrier.definition.transport == TransportProfile.NATIVE_DROPSHIP) {
            val angle = carrier.heading.toFloat() - 90f
            val airSide = if (negativeSide) -7f else 7f
            x = carrier.position.x.toFloat() + GroundMath.cos(angle) * -9f +
                GroundMath.cos(angle + 90f) * airSide + GroundMath.sin(angle + 90f) * airSide
            y = carrier.position.y.toFloat() + GroundMath.sin(angle) * -9f
        } else {
            x = carrier.position.x.toFloat() + GroundMath.cos(rear) * 7f + GroundMath.cos(carrier.heading.toFloat()) * side
            y = carrier.position.y.toFloat() + GroundMath.sin(rear) * 7f + GroundMath.sin(carrier.heading.toFloat()) * side
        }
        val candidates = listOf(x to y, x + 10f to y, x - 10f to y, x - 20f to y + 10f, x - 20f to y - 10f)
        val blocking = map.blockingFor(UnitLocomotion.movement(passenger).type)
        return candidates.firstNotNullOfOrNull { (px, py) ->
            val column = (px / map.tileWidth).toInt(); val row = (py / map.tileHeight).toInt()
            val candidatePos = Position(px.toDouble(), py.toDouble())
            if (column in 0 until map.widthTiles && row in 0 until map.heightTiles &&
                !blocking.isBlocked(column, row) &&
                PlayableZoneRuntime.isPositionPlayable(candidatePos, map)
            ) {
                candidatePos.takeIf(acceptsPosition)
            } else null
        }
    }

    /** Single authoritative load admission for both immediate and Shift-queued load orders. */
    fun validateLoadAdmission(
        action: LoadAction,
        actor: MutableUnit,
        target: MutableUnit,
        units: Map<String, MutableUnit>,
        queued: Boolean = false,
    ): SimulationError? {
        val carrier = if (action.direction == LoadDirection.INTO) target else actor
        val passenger = if (action.direction == LoadDirection.INTO) actor else target
        if (action.direction != LoadDirection.INTO && carrier.ownerPlayerId != passenger.ownerPlayerId)
            return SimulationError("invalid-passenger", "Carrier cannot take foreign passengers")
        return admission(carrier, passenger, units, checkRuntimeState = !queued)
    }

    fun request(action: LoadAction, actor: MutableUnit, target: MutableUnit,
                units: Map<String, MutableUnit>): TransportChange {
        validateLoadAdmission(action, actor, target, units, queued = false)?.let { return TransportChange(error = it) }
        actor.taskQueue = UnitTaskQueue().append(UnitTask(
            if (action.direction == LoadDirection.INTO) UnitTaskKind.LOAD_INTO else UnitTaskKind.LOAD_UP,
            action.actionId, targetUnitId = target.unitId, atStep = action.atStep))
        actor.attackCommand = null
        actor.cancelRoute()
        return advanceLoading(actor, units, allowHullContact = false) ?: error("A new load order must be active")
    }

    fun advanceLoading(actor: MutableUnit, units: Map<String, MutableUnit>, allowHullContact: Boolean = true): TransportChange? {
        val task = actor.tasks.firstOrNull()?.takeIf { it.kind == UnitTaskKind.LOAD_INTO || it.kind == UnitTaskKind.LOAD_UP }
            ?: return null
        val target = units[task.targetUnitId]
        val into = task.kind == UnitTaskKind.LOAD_INTO
        val carrier = if (into) target else actor
        val passenger = if (into) actor else target
        val failure = if (carrier == null || passenger == null) SimulationError("target-unavailable", "Loading target is not available")
            else if (!into && carrier.ownerPlayerId != passenger.ownerPlayerId)
                SimulationError("invalid-passenger", "Carrier cannot take foreign passengers")
            else admission(carrier, passenger, units)
        if (failure != null) {
            finishOrder(actor)
            return TransportChange(error = failure, event = Event("loading-cancelled", actor.unitId))
        }
        checkNotNull(carrier); checkNotNull(passenger); checkNotNull(target)
        if (!inBoardingRange(carrier, passenger, into, allowHullContact))
            return TransportChange(approach = target.position)
        val state = checkNotNull(carrier.transportState)
        carrier.transportState = state.copy(passengerIds = immutable(state.passengerIds + passenger.unitId))
        passenger.carriedBy = carrier.unitId
        passenger.factoryExitPhasing = false
        finishOrder(actor)
        return TransportChange(event = Event("unit-loaded", carrier.unitId), boardedUnitId = passenger.unitId)
    }

    internal fun canBoardNow(actor: MutableUnit, target: MutableUnit, units: Map<String, MutableUnit>): Boolean =
        canBoard(actor, target, units, hullContactReached = false)

    fun isBoarding(unit: MutableUnit, units: Map<String, MutableUnit>): Boolean {
        for (actor in units.values) {
            val task = actor.tasks.firstOrNull() ?: continue
            if (task.kind != UnitTaskKind.LOAD_INTO && task.kind != UnitTaskKind.LOAD_UP) continue
            if (actor !== unit && task.targetUnitId != unit.unitId) continue
            val target = units[task.targetUnitId] ?: continue
            if (canBoard(actor, target, units, hullContactReached = false)) return true
        }
        return false
    }

    fun isLoadingPairAtContact(first: MutableUnit, second: MutableUnit, units: Map<String, MutableUnit>): Boolean =
        canBoard(first, second, units, hullContactReached = true) || canBoard(second, first, units, hullContactReached = true)

    private fun canBoard(actor: MutableUnit, target: MutableUnit, units: Map<String, MutableUnit>,
                         hullContactReached: Boolean): Boolean {
        val task = actor.tasks.firstOrNull()?.takeIf { it.targetUnitId == target.unitId } ?: return false
        val into = task.kind == UnitTaskKind.LOAD_INTO
        if (!into && task.kind != UnitTaskKind.LOAD_UP) return false
        val carrier = if (into) target else actor
        val passenger = if (into) actor else target
        return (hullContactReached || inBoardingRange(carrier, passenger, into, allowHullContact = true)) &&
            admission(carrier, passenger, units) == null
    }

    private fun inBoardingRange(carrier: MutableUnit, passenger: MutableUnit, into: Boolean,
                                allowHullContact: Boolean): Boolean {
        val x = carrier.position.x.toFloat() - passenger.position.x.toFloat()
        val y = carrier.position.y.toFloat() - passenger.position.y.toFloat()
        val squared = x * x + y * y
        val centerInRange = if (into) squared < 441f else squared <= 441f
        // A valid order can finish at hull contact before the native center threshold.
        return centerInRange || (allowHullContact && UnitContact.inHullContact(passenger, carrier))
    }

    private fun finishOrder(actor: MutableUnit) {
        actor.taskQueue = actor.taskQueue.pop()
        actor.cancelRoute(clearRequested = true)
    }

    private fun openCarrier(unit: MutableUnit) = unit.definition.transportSettings?.neutralAny == true &&
        NeutralSeats.isPassive(unit.ownerPlayerId)

    fun keepOwner(unit: MutableUnit) = unit.definition.transportSettings?.keepCargoTeam == true || openCarrier(unit)

    fun settleCarriers(state: StepState, input: Scenario, delta: Double) {
        if (input.unitDefinitions.values.none { it.transportSettings?.let { cfg -> cfg.revert || cfg.heal > 0 } == true }) return
        for (unit in state.units.values) {
            val cfg = unit.definition.transportSettings ?: continue
            val cargo = unit.transportState ?: continue
            if (!unit.alive || unit.reclaimed) continue
            if (cfg.revert && unit.carriedBy == null && unit.attachment == null && cargo.passengerIds.isEmpty() && !NeutralSeats.isPassive(unit.ownerPlayerId))
                NeutralSeats.applyOwnerChangeInState(state,state,unit,NeutralSeats.PASSIVE_ID,input.players,input,true)
            if (cfg.heal <= 0) continue
            for (id in cargo.passengerIds) {
                val passenger = state.units[id]?.takeIf { it.alive && !it.deathPending } ?: continue
                val hp = passenger.health ?: continue
                val max = state.slots.maxHp(passenger) ?: continue
                if (hp < max) {
                    passenger.health = minOf(max, hp + cfg.heal * delta)
                    state.scriptEdges?.health(state, passenger, hp, unit)
                }
            }
        }
    }

    private fun admission(
        carrier: MutableUnit,
        passenger: MutableUnit,
        units: Map<String, MutableUnit>,
        checkRuntimeState: Boolean = true,
    ): SimulationError? {
        val state = carrier.transportState
            ?: return SimulationError("not-carrier", "Target has no transport capability")
        val nautilus = carrier.definition.transport == TransportProfile.NAUTILUS_SUBMERGED
        val settings = carrier.definition.transportSettings
        val requiredMovement = settings?.passengerMovement
        if (nautilus && carrier.definition.movement.type != MovementType.HOVER)
            return SimulationError("invalid-passenger", "Passenger does not meet this form's ordinary load requirements")
        if (!carrier.alive || !passenger.alive || carrier.constructionProgress < 1f || passenger.constructionProgress < 1f ||
            carrier.carriedBy != null || passenger.carriedBy != null || passenger.attachment != null || carrier === passenger ||
            carrier.ownerPlayerId != passenger.ownerPlayerId && !openCarrier(carrier) || passenger.transportState != null && settings?.blockCarriers != false ||
            passenger.definition.building != null ||
            (if (settings?.native == true) !eligible(settings, passenger.definition)
                else if (requiredMovement != null) UnitLocomotion.movement(passenger).type != requiredMovement
                else if (nautilus) passenger.definition.movement.type !in setOf(MovementType.WATER, MovementType.HOVER, MovementType.OVER_CLIFF_WATER)
                else passenger.definition.movement.type in setOf(MovementType.AIR, MovementType.WATER, MovementType.NONE)))
            return SimulationError("invalid-passenger", "Unit cannot board this carrier")
        if (!checkRuntimeState) return null
        if (state.unloading) return SimulationError("transport-unloading", "Carrier is unloading")
        if (state.passengerIds.sumOf { space(carrier, units.getValue(it)).toLong() } +
                space(carrier, passenger).toLong() > capacity(carrier).toLong())
            return SimulationError("transport-full", "Carrier has no capacity for this passenger")
        return null
    }

    fun observe(carrier: MutableUnit, units: Map<String, MutableUnit>, permitted: Boolean = true): TransportObservation? = carrier.transportState?.let {
        TransportObservation(immutable(it.passengerIds), it.passengerIds.size,
            it.passengerIds.sumOf { id -> space(carrier, units.getValue(id)).toLong() }.toInt(),
            capacity(carrier), it.unloading, it.unloadRemaining,
            permitted && carrier.definition.transportSettings?.option != false && mayUnload(carrier, it.liquid) &&
                carrier.alive && carrier.constructionProgress >= 1f && !it.unloading && it.passengerIds.isNotEmpty(),
            immutable(it.passengerIds.map { id -> units.getValue(id).typeId }))
    }
}

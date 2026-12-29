package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.economy.UnitRegistration
import com.rustedwarfare.reforge.core.sim.units.Transport
import com.rustedwarfare.reforge.core.sim.units.UnitAttachments

internal object MountActions {
    fun apply(state: StepState, input: Scenario, unit: MutableUnit, change: MountChange,
              resolve: (LogicNode) -> UnitMarker?, reserve: (Int) -> Boolean, destroy: (MutableUnit) -> Unit, add: (MutableUnit,String,Double) -> Unit) {
        if (change.detach) UnitAttachments.disconnect(state,unit)
        val layout = unit.definition.attachmentLayout
        if (layout?.generic == true) {
            val slots = layout.slots.filter { slot ->
                slot.policy != null && (change.slots.isEmpty() || slot.policy.name.lowercase() in change.slots)
            }
            var remaining = change.delete
            for (slot in slots.asReversed()) {
                val child = unit.attachmentIds[slot.number]?.let(state.units::get) ?: continue
                when {
                    remaining > 0 -> {
                        Transport.releaseNow(state,unit,child,input.map,discard=true)
                        destroy(child)
                        remaining--
                    }
                    change.unload -> Transport.releaseNow(state,unit,child,input.map)
                    change.disconnect -> UnitAttachments.disconnect(state,child)
                }
            }
            // Only explicitly selected slots may be replaced. Untargeted additions use empty slots.
            val free = slots.filter { it.policy?.transported == false &&
                (it.number !in unit.attachmentIds || change.slots.isNotEmpty()) }
                .sortedBy { it.number in unit.attachmentIds }.take(256).iterator()
            var budget = 256
            outer@ for (item in change.add) for (index in 0 until item.count) {
                if (!free.hasNext()) break@outer
                val origin = if (item.origin == null) null else resolve(item.origin) ?: continue
                val owner = if (item.hostile) "neutral_hostile" else origin?.owner?.takeUnless { it == unit.ownerPlayerId }
                val size = ModularSpiderRules.spawnSize(item.type,input.unitDefinitions) ?: break@outer
                if (size > budget || !reserve(size)) break@outer
                budget -= size
                val slot = free.next()
                unit.attachmentIds[slot.number]?.let(state.units::get)?.let { previous ->
                    Transport.releaseNow(state,unit,previous,input.map,discard=true)
                    destroy(previous)
                }
                val child = UnitRegistration.attached(state,input,unit,slot,item.type,owner,
                    item.height + (origin?.height ?: 0.0),item.direction + (origin?.heading ?: 0.0))
                if (slot.policy?.keepTeam == true) child.attachment = child.attachment?.copy(keptOwner=child.ownerPlayerId)
                unit.attachmentIds = unit.attachmentIds + (slot.number to child.unitId)
                UnitAttachments.synchronize(unit,child,slot,input.map,state)
                UnitAttachments.initialize(state,input,child)
                for ((key,amount) in item.resources) add(child,key,amount)
            }
        }
        var count = change.discard
        val manifest = unit.transportState?.passengerIds.orEmpty()
        for (index in manifest.indices.reversed()) {
            val passenger = state.units[manifest[index]] ?: continue
            if (count > 0 && (change.tags.isEmpty() || change.tags.any { state.slots.hasTag(passenger,it) })) {
                Transport.releaseNow(state,unit,passenger,input.map,discard=true)
                destroy(passenger)
                count--
            } else if (change.force && (change.cargoSlot == null || change.cargoSlot == index)) {
                Transport.releaseNow(state,unit,passenger,input.map)
            }
        }
        if (change.start) Transport.beginUnloading(unit)
        if (unit.transportState != null) UnitAttachments.bindCargo(state,unit,input.map)
    }
}

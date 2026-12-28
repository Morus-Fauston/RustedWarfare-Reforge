package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.units.*
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.combat.OrdinaryWeapon

internal fun ModAction.allowedIn(input: Scenario, unit: MutableUnit): Boolean {
    if (input.nukesEnabled) return true
    fun locked(id: String?) = id != null && input.unitDefinitions[id]?.rules?.construction?.noNuke == true
    return !control.noNuke && unit.definition.rules?.construction?.noNuke != true && !locked(temporary) && !locked(convert)
}

internal fun StepState.orderHolds(unit: MutableUnit, input: Scenario): Boolean {
    if (unit.definition.modActions == null && slots.overlay(unit)?.progress?.previousForm == null) return false
    val head = modBus?.actors?.get(unit.worldId to unit.unitId)?.queue?.firstOrNull() ?: return false
    val action = actionSet(unit,input)?.actions?.get(head.name) ?: return false
    return action.control.hold && action.allowedIn(input,unit)
}

internal fun ModActor.coolDown(set: ModActionSet, action: ModAction) {
    val control = action.control
    if (action.cooldown <= 0 && control.allCooldown <= 0) return
    val selection = control.cooldownTargets
    for ((key, candidate) in set.actions) {
        val group = candidate.control
        val chosen = if (selection.isEmpty()) group.id == control.id else
            key in selection || group.id in selection || group.tags.any { it in selection }
        val duration = maxOf(control.allCooldown, if (chosen) action.cooldown else 0.0)
        if (duration > 0) cooldown[key] = maxOf(duration,cooldown[key] ?: 0.0)
    }
}

internal fun OrderControl.orient(unit: MutableUnit, point: Position?, delta: Double): Boolean {
    if (hold) {
        unit.speed = 0.0
        unit.flightVelocity = Position(0.0,0.0)
    }
    if (rotate == null && !aim) return true
    val base = if (aim && point != null) ScreenPlane.desired(unit.position,point) else 90.0
    var desired = ScreenPlane.normalize(base + (rotate ?: 0.0))
    val slot = turret?.let { unit.definition.combat?.weaponAssembly?.byName?.get(it) }
    val gun = if (turret == null) null else if (slot != null && unit.namedWeaponSlots != null)
        unit.requireNamedWeaponSlot(turret) else unit.combat
    if (backwards && kotlin.math.abs(ScreenPlane.difference(desired,gun?.turretHeading ?: unit.heading)) > 90)
        desired = ScreenPlane.normalize(desired + 180.0)
    if (gun != null) {
        val residual = OrdinaryWeapon.turnTo(unit,desired,delta,gun,slot?.profile ?: checkNotNull(unit.definition.combat))
        // Returning to idle between two order ticks would undo the turn and stall the queue.
        if (wait && kotlin.math.abs(residual) >= .01) gun.idleHold = maxOf(gun.idleHold,delta.toFloat())
    } else {
        val offset = ScreenPlane.displacement(desired,100.0)
        val dest = Position(unit.position.x + offset.x,unit.position.y + offset.y)
        if (unit.mechState != null) MechMotion.turn(unit,dest,delta)
        else BodyMotion.turnOrdinary(unit,dest,delta)
    }
    return !wait || kotlin.math.abs(ScreenPlane.difference(desired,gun?.turretHeading ?: unit.heading)) < 0.01
}

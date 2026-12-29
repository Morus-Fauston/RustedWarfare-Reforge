package com.rustedwarfare.reforge.core.sim.combat

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.navigation.*

internal fun StepRuntimeAccess.payForShot(unit: MutableUnit, weapon: NamedWeaponDefinition): Boolean {
    val cost = weapon.firing?.cost?.takeIf { it.isNotEmpty() } ?: return true
    val step = currentStepState
    val bus = step.modBus ?: ModEventActionBus().also { step.modBus = it }
    return ModActionExecutor(step,checkNotNull(currentScenario),bus).payShot(unit,cost,weapon.energyUsage,this)
}

/** Tag-based defense uses the mount's own clock, payload and price. */
internal object TaggedInterception {
    fun advance(runtime: StepRuntimeAccess, combat: CombatSimulation, unit: MutableUnit, input: Scenario): Boolean {
        val assembly = unit.definition.combat?.weaponAssembly ?: return false
        val step = runtime.currentStepState
        var tagged = false
        for (slot in assembly.slots) {
            val mount = slot.definition
            val profile = mount.interception?.takeIf { it.tags.isNotEmpty() } ?: continue
            tagged = true
            val state = unit.namedWeaponSlots?.get(slot.index) ?: unit.combat ?: continue
            if (!unit.alive || state.cooldown > 0 || !WeaponEnergy.canFire(unit,mount.energyUsage)) continue
            val target = ProjectileInterception.target(unit,step.projectiles,step.units,input.players,tagged=profile) ?: continue
            if (!CombatTargetQuery.conditionAllows(unit,unit,mount,input.map)) continue
            val gate = mount.firing?.gate
            if (gate != null) {
                val bus = step.modBus ?: ModEventActionBus().also { step.modBus = it }
                if (LogicBooleanEvaluator(step,input,unit,step.units[target.sourceUnitId],bus).evaluate(gate) != true) continue
            }
            if (!runtime.payForShot(unit,mount)) continue
            WeaponEnergy.consume(unit,mount.energyUsage)
            state.cooldown = mount.shootDelay * (step.slots.overlay(unit)?.stats?.fireRate ?: 1.0)
            if (unit.namedWeaponSlots != null) NamedWeaponRuntime.fired(unit,mount,slot.index)
            val muzzle = NamedWeaponRuntime.muzzleSlot(unit,assembly,slot,state)
            val round = mount.projectile
            val shot = MutableProjectile(runtime.allocateObjectId(),unit.unitId,null,muzzle,
                ScreenPlane.desired(muzzle,target.position),round.life,Position(0.0,0.0),0f,round.speed,round.directDamage,
                height=unit.launchHeight(mount),instant=round.instant,nonDeflectable=round.nonDeflectable,
                sourceWeaponName=mount.name,acceleration=round.acceleration,ballistic=round.ballistic,
                appearance=ProjectileAppearance.fromDescriptor(round.appearance,ProjectileAppearance.INTERCEPTOR),
                interception=InterceptionCourse(target.objectId,target.position,target.position,target.height.toFloat(),custom=true),
                sourceOwnerId=unit.ownerPlayerId,damageModifiers=round.damageModifiers)
            combat.registerProjectile(shot)
            combat.emitWorldSound(mount.fireSound,muzzle)
            step.pendingProjectileEvents += ProjectileEventObservation("born",combat.projectileObservation(shot))
            step.pendingEvents += Event("projectile-fired",unit.unitId)
        }
        return tagged
    }

    fun advanceRound(shot: MutableProjectile, track: InterceptionCourse, delta: Double): Boolean {
        if (shot.instant) return true
        if (shot.ballistic != null) return BallisticFlight.move(shot,track.position,track.height,delta)
        val dx = track.position.x - shot.position.x
        val dy = track.position.y - shot.position.y
        val dz = track.height - shot.height
        val distance = StrictMath.hypot(StrictMath.hypot(dx,dy),dz)
        val travel = shot.speed * delta
        val fraction = if (distance == 0.0) 1.0 else minOf(travel / distance,1.0)
        shot.heading = ScreenPlane.desired(shot.position,track.position)
        shot.position = Position(shot.position.x + dx * fraction,shot.position.y + dy * fraction)
        shot.height += dz * fraction
        shot.remainingLife = maxOf(0.0,shot.remainingLife - delta)
        shot.acceleration?.let {
            val increment = it.acceleration * delta
            shot.speed = approach(shot.speed,it.targetSpeed,increment)
        }
        return distance <= travel + 6.0
    }
}

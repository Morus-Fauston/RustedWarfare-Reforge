package com.rustedwarfare.reforge.core.sim.combat
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.content.PointDefenseProfile
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/** Runs in each live unit's slot, before that step's projectile movement. */
internal object PointDefense {
    fun muzzle(unit: MutableUnit): Position = unit.definition.pointDefense?.muzzle(unit.position, unit.heading) ?: unit.position

    fun advance(
        unit: MutableUnit,
        delta: Double,
        projectiles: List<MutableProjectile>,
        units: Map<String, MutableUnit>,
        teams: Map<String, String?>,
        interceptableIndex: InterceptableProjectileIndex?,
        runtime: StepRuntimeAccess,
        onHit: (PointDefenseProfile, Position, MutableProjectile) -> Unit,
    ) {
        if (unit.pointDefense == null) return
        val profile = unit.definition.pointDefense ?: return
        val module = profile.attachedBarrel != null
        if (!module) recharge(unit, delta)
        fun fire(mount: PointDefenseProfile) {
            val muzzle = mount.muzzle(unit.position, unit.heading)
            val shot = deflect(unit, projectiles, units, teams, muzzle, mount.range, mount.cost, mount.energyUsage, interceptableIndex)
            if (shot != null) onHit(mount, muzzle, shot)
        }
        val battery = profile.battery
        if (battery == null) fire(profile) else for ((mount, gate) in battery.mounts) {
            if (gate != null) {
                val step = runtime.currentStepState
                val bus = step.modBus ?: ModEventActionBus().also { step.modBus = it }
                val evaluator = LogicBooleanEvaluator(step, checkNotNull(runtime.currentScenario), unit, null, bus)
                if (evaluator.evaluate(gate) != true) continue
            }
            fire(mount)
        }
        if (module) recharge(unit, delta)
    }

    private fun recharge(unit: MutableUnit, delta: Double) {
        val state = checkNotNull(unit.ensureMutablePointDefense())
        val profile = checkNotNull(unit.definition.pointDefense)
        val replenished = state.energy + profile.recharge * delta.toFloat()
        require(replenished.isFinite()) { "Defense energy must remain finite" }
        state.energy = minOf(1f, replenished)
        if (state.energy >= 1f) state.exhausted = false
        if (unit.attachment != null) unit.attachmentLaserExhausted = state.exhausted
    }

    private fun deflect(
        unit: MutableUnit,
        projectiles: List<MutableProjectile>,
        units: Map<String, MutableUnit>,
        teams: Map<String, String?>,
        muzzle: Position,
        range: Double,
        cost: Float,
        sharedEnergyUsage: Float,
        interceptableIndex: InterceptableProjectileIndex?,
    ): MutableProjectile? {
        val state = checkNotNull(unit.pointDefense)
        val usesSharedPool = sharedEnergyUsage > 0f && unit.definition.energy != null
        if (usesSharedPool) {
            if (!WeaponEnergy.canFire(unit, sharedEnergyUsage)) return null
        } else if (state.exhausted || state.energy <= 0f) {
            return null
        }
        require(muzzle.x.isFinite() && muzzle.y.isFinite()) { "Defense muzzle must remain finite" }
        val candidate = if (interceptableIndex != null) {
            interceptableIndex.findTarget(unit, muzzle, range, units, teams)
        } else {
            fun allied(owner: String): Boolean = owner == unit.ownerPlayerId ||
                teams[unit.ownerPlayerId]?.let { it == teams[owner] } == true
            projectiles.firstOrNull { shot ->
                shot.alive && !shot.instant && !shot.nonDeflectable && !shot.intercepted &&
                    (shot.age > 7f || shot.age > 2f && shot.speed > 8.0) &&
                    ScreenPlane.distanceSquared(muzzle, shot.position) < range * range && shot.height >= -1.0 &&
                    (units[shot.targetUnitId]?.let { allied(it.ownerPlayerId) } == true ||
                        (shot.sourceOwnerId ?: units[shot.sourceUnitId]?.ownerPlayerId)?.let { !allied(it) } == true)
            }
        } ?: return null
        candidate.deflectionHealth -= 1.01f
        if (candidate.deflectionHealth <= 0f) candidate.intercepted = true
        if (usesSharedPool) {
            WeaponEnergy.consume(unit, sharedEnergyUsage)
        } else {
            val mutableState = checkNotNull(unit.ensureMutablePointDefense())
            mutableState.energy -= cost
            if (mutableState.energy < 0f) { mutableState.energy = 0f; mutableState.exhausted = true }
        }
        return candidate
    }
}

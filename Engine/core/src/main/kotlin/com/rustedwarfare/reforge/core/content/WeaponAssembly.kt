package com.rustedwarfare.reforge.core.content

import java.util.Collections

/** Effective immutable configuration; every live unit keeps its own clocks and targets. */
class AssembledWeapon internal constructor(val definition: NamedWeaponDefinition, val profile: CombatProfile)

/** Declaration order and effective defaults compiled from one actual content definition. */
class WeaponAssembly private constructor(slots: List<AssembledWeapon>, val usesNamedState: Boolean) {
    val slots: List<AssembledWeapon> = Collections.unmodifiableList(ArrayList(slots))
    val byName: Map<String, AssembledWeapon> = Collections.unmodifiableMap(
        slots.associateByTo(linkedMapOf()) { it.definition.name })
    private val parents = this.slots.associate { slot ->
        slot.definition.name to slot.definition.attachedTo?.let(byName::getValue)
    }
    private val delayFollowers = this.slots.associate { leader ->
        leader.definition.name to Collections.unmodifiableList(this.slots.filter {
            it.definition.linkDelayWithTurret == leader.definition.name
        })
    }
    private val delayComponents: Map<String, List<AssembledWeapon>> = run {
        val result = HashMap<String, List<AssembledWeapon>>(this.slots.size)
        for (start in this.slots) {
            val startName = start.definition.name
            if (startName in result) continue
            val visited = LinkedHashSet<String>()
            val queue = ArrayDeque<String>()
            visited.add(startName)
            queue.add(startName)
            while (queue.isNotEmpty()) {
                val curName = queue.removeFirst()
                val cur = byName.getValue(curName)
                cur.definition.linkDelayWithTurret?.let { leaderName ->
                    if (leaderName in byName && visited.add(leaderName)) queue.add(leaderName)
                }
                for (follower in delayFollowers.getValue(curName)) {
                    if (visited.add(follower.definition.name)) queue.add(follower.definition.name)
                }
            }
            val component = Collections.unmodifiableList(this.slots.filter { it.definition.name in visited })
            for (name in visited) result[name] = component
        }
        result
    }

    internal val distinctDelayComponents: List<List<AssembledWeapon>> = run {
        val seen = java.util.IdentityHashMap<List<AssembledWeapon>, Boolean>()
        val result = ArrayList<List<AssembledWeapon>>()
        for (slot in this.slots) {
            val component = delayComponents.getValue(slot.definition.name)
            if (seen.put(component, true) == null) {
                result += component
            }
        }
        Collections.unmodifiableList(result)
    }

    fun parent(name: String): AssembledWeapon? = parents.getValue(name)
    fun followers(name: String): List<AssembledWeapon> = delayFollowers.getValue(name)
    fun delayComponent(name: String): List<AssembledWeapon> = delayComponents.getValue(name)

    companion object {
        fun compile(base: CombatProfile): WeaponAssembly = WeaponAssembly(
            base.namedWeapons?.ordered.orEmpty().mapIndexed { index, weapon ->
                AssembledWeapon(weapon, base.copy(
                    projectile = weapon.projectile, shootDelay = weapon.shootDelay, turretSize = weapon.turretSize,
                    turretTurnSpeed = weapon.turnSpeed, turretTurnAcceleration = weapon.turnAcceleration,
                    turretTurnDeceleration = weapon.turnDeceleration ?: base.turretTurnDeceleration,
                    mount = weapon.mount, turretImagePath = weapon.imagePath, turretImageScale = weapon.imageScale,
                    recoil = weapon.recoil, fireSound = weapon.fireSound, namedWeapons = null,
                    idleSweep = weapon.idleSweep ?: base.idleSweep,
                    barrelX = weapon.barrelX ?: if (index == 0) base.barrelX else 0.0,
                    oddShotOffset = weapon.oddShotOffset ?: if (index == 0) base.oddShotOffset else 0.0,
                    energyUsage = weapon.energyUsage))
            }, requiresNamedState(base))

        /** Preserve the existing scalar route for ordinary single-weapon content. */
        internal fun requiresNamedState(combat: CombatProfile): Boolean = combat.namedWeapons?.let { catalog ->
            catalog.ordered.size > 1 || catalog.ordered.any { weapon ->
                weapon.minimumRange > 0.0 || weapon.maximumRange?.let { it < combat.attackRange } == true ||
                    !weapon.canAttackLandUnits || weapon.warmup != 0.0 || weapon.warmupNoReset ||
                    weapon.warmupShootDelayTransfer != 0.0 || !weapon.canShoot || weapon.aimMaxAngle != 5.0 ||
                    weapon.attachedTo != null || weapon.slave || weapon.linkDelayWithTurret != null ||
                    weapon.limitingAngle?.let { it != -1.0 } == true || weapon.idleDirection != 0.0 ||
                    weapon.barrelX != null || weapon.oddShotOffset != null || weapon.energyUsage != 0f ||
                    weapon.condition != null || weapon.landCondition != null ||
                    weapon.projectile.retargetOnDeath || weapon.projectile.beam != null
            }
        } == true
    }
}

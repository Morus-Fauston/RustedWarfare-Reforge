package com.rustedwarfare.reforge.core.content

import java.util.Collections

/** Effective immutable configuration; every live unit keeps its own clocks and targets. */
class AssembledWeapon internal constructor(
    val index: Int,
    val definition: NamedWeaponDefinition,
    val profile: CombatProfile,
) {
    internal val hasSafeOffsets: Boolean =
        profile.mount.localX.isFinite() && profile.mount.localY.isFinite() &&
            profile.turretSize.isFinite() && profile.barrelX.isFinite() &&
            profile.oddShotOffset.isFinite() && profile.recoil.offset.isFinite() &&
            kotlin.math.abs(profile.mount.localX) < 1e150 && kotlin.math.abs(profile.mount.localY) < 1e150 &&
            kotlin.math.abs(profile.turretSize) < 1e150 && kotlin.math.abs(profile.barrelX) < 1e150 &&
            kotlin.math.abs(profile.oddShotOffset) < 1e150 && kotlin.math.abs(profile.recoil.offset) < 1e150
}

/** Declaration order and effective defaults compiled from one actual content definition. */
class WeaponAssembly private constructor(slots: List<AssembledWeapon>, val usesNamedState: Boolean) {
    val slots: List<AssembledWeapon> = Collections.unmodifiableList(ArrayList(slots))
    val byName: Map<String, AssembledWeapon> = Collections.unmodifiableMap(
        slots.associateByTo(linkedMapOf()) { it.definition.name },
    )
    val indexByName: Map<String, Int> = Collections.unmodifiableMap(
        slots.associateTo(HashMap(slots.size * 2 + 2)) { it.definition.name to it.index },
    )
    private val parents = this.slots.associate { slot ->
        slot.definition.name to slot.definition.attachedTo?.let(byName::getValue)
    }
    internal val parentIndices: IntArray = IntArray(this.slots.size) { i ->
        this.slots[i].definition.attachedTo?.let { indexByName.getValue(it) } ?: -1
    }
    private val delayFollowers = this.slots.associate { leader ->
        leader.definition.name to Collections.unmodifiableList(
            this.slots.filter { it.definition.linkDelayWithTurret == leader.definition.name },
        )
    }
    internal val followerIndices: Array<IntArray> = Array(this.slots.size) { i ->
        val leaderName = this.slots[i].definition.name
        delayFollowers.getValue(leaderName).asSequence()
            .filter { it.index != i }
            .map { it.index }
            .toList()
            .toIntArray()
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

    internal val exclusiveCooldownIndices: Array<IntArray> = Array(this.slots.size) { i ->
        val self = this.slots[i].definition
        if (!self.canShoot || self.shootDelay >= 9000.0) {
            IntArray(0)
        } else {
            delayComponents.getValue(self.name).asSequence()
                .filter { other ->
                    other.index != i && shareExclusiveDomainCooldown(self, other.definition)
                }
                .map { it.index }
                .toList()
                .toIntArray()
        }
    }

    internal val bodySlotIndex: Int = indexByName["body"] ?: -1

    internal val interceptionSlotIndex: Int = run {
        var found = -1
        var count = 0
        for (slot in this.slots) {
            if (slot.definition.interception != null) {
                found = slot.index
                count++
            }
        }
        if (count == 1) found else -1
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

    fun indexOf(name: String): Int = indexByName[name] ?: -1
    fun parent(name: String): AssembledWeapon? = parents.getValue(name)
    fun followers(name: String): List<AssembledWeapon> = delayFollowers.getValue(name)
    fun delayComponent(name: String): List<AssembledWeapon> = delayComponents.getValue(name)

    companion object {
        private fun shareExclusiveDomainCooldown(a: NamedWeaponDefinition, b: NamedWeaponDefinition): Boolean {
            if (!a.canShoot || !b.canShoot || a.shootDelay >= 9000.0 || b.shootDelay >= 9000.0) return false
            return !(a.canAttackLandUnits && b.canAttackLandUnits) &&
                !(a.canAttackFlyingUnits && b.canAttackFlyingUnits) &&
                !(a.canAttackUnderwaterUnits && b.canAttackUnderwaterUnits)
        }

        fun compile(base: CombatProfile): WeaponAssembly = WeaponAssembly(
            base.namedWeapons?.ordered.orEmpty().mapIndexed { index, weapon ->
                AssembledWeapon(
                    index,
                    weapon,
                    base.copy(
                        projectile = weapon.projectile,
                        shootDelay = weapon.shootDelay,
                        turretSize = weapon.turretSize,
                        turretTurnSpeed = weapon.turnSpeed,
                        turretTurnAcceleration = weapon.turnAcceleration,
                        turretTurnDeceleration = weapon.turnDeceleration ?: base.turretTurnDeceleration,
                        mount = weapon.mount,
                        turretImagePath = weapon.imagePath,
                        turretImageScale = weapon.imageScale,
                        recoil = weapon.recoil,
                        fireSound = weapon.fireSound,
                        namedWeapons = null,
                        idleSweep = weapon.idleSweep ?: base.idleSweep,
                        barrelX = weapon.barrelX ?: if (index == 0) base.barrelX else 0.0,
                        oddShotOffset = weapon.oddShotOffset ?: if (index == 0) base.oddShotOffset else 0.0,
                        energyUsage = weapon.energyUsage,
                    ),
                )
            },
            requiresNamedState(base),
        )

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

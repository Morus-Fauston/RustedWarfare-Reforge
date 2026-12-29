package com.rustedwarfare.reforge.core.sim.combat
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.AssembledWeapon
import com.rustedwarfare.reforge.core.content.NamedWeaponDefinition
import com.rustedwarfare.reforge.core.content.CombatProfile
import com.rustedwarfare.reforge.core.content.WeaponAssembly
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/** Stack-scoped world inputs. Candidates are selected by the host; lookup never grants visibility. */
internal class NamedWeaponFrame(
    var worldSeed: Int,
    var counter: Int,
    var delta: Double,
    var players: List<Player>,
    var units: Map<String, MutableUnit>,
    var candidates: List<MutableUnit>,
    var primary: MutableUnit?,
    var manual: MutableUnit?,
    var map: MapDefinition,
    var beamOffsets: Map<String, Position> = emptyMap(),
) {
    var slots: UnitSlots? = null
    var pendingScan: (() -> List<MutableUnit>)? = null

    fun fallbackCandidates(): List<MutableUnit> {
        pendingScan?.let {
            pendingScan = null
            candidates = it()
        }
        return candidates
    }

    private var targets = arrayOfNulls<MutableUnit>(0)

    fun prepareTargets(n: Int) {
        if (targets.size < n) targets = arrayOfNulls(n)
        else targets.fill(null)
    }

    fun select(i: Int, target: MutableUnit?) { targets[i] = target }

    fun target(i: Int, state: MutableCombat): MutableUnit? {
        val id = state.targetId ?: return null
        val u = targets[i]
        if (u != null && u.unitId == id && slots?.get(u.slotIndex) === u) return u
        return units[id]
    }

    fun reset(
        worldSeed: Int,
        counter: Int,
        delta: Double,
        players: List<Player>,
        units: Map<String, MutableUnit>,
        candidates: List<MutableUnit>,
        primary: MutableUnit?,
        manual: MutableUnit?,
        map: MapDefinition,
        beamOffsets: Map<String, Position>,
    ): NamedWeaponFrame {
        this.worldSeed = worldSeed
        this.counter = counter
        this.delta = delta
        this.players = players
        this.units = units
        this.candidates = candidates
        this.primary = primary
        this.manual = manual
        this.map = map
        this.beamOffsets = beamOffsets
        return this
    }

    fun clearReferences() {
        pendingScan = null
        slots = null
        targets.fill(null)
        this.units = emptyMap()
        this.candidates = emptyList()
        this.primary = null
        this.manual = null
        this.beamOffsets = emptyMap()
    }
}

/** Per-weapon geometry reads the real named state without switching the unit's definition. */
internal object NamedWeaponRuntime {
    // cg.ab constructor default in the fixed original turret evidence.
    private const val DEFAULT_LIMITING_RANGE = 99999.0

    fun inRange(unit: MutableUnit, target: MutableUnit, players: List<Player>, map: MapDefinition): Boolean {
        val assembly = checkNotNull(unit.definition.combat).weaponAssembly
        val slots = assembly.slots
        val parentIndices = assembly.parentIndices
        for (i in 0 until slots.size) {
            val weapon = slots[i].definition
            if (!weapon.canShoot) continue
            if (!qualifies(unit, target, weapon, players, map, slotIndex = i)) continue
            val parentIdx = parentIndices[i]
            if (parentIdx < 0 || qualifies(unit, target, slots[parentIdx].definition, players, map, slotIndex = parentIdx)) {
                return true
            }
        }
        return false
    }

    fun usesNamedState(combat: CombatProfile): Boolean = combat.weaponAssembly.usesNamedState

    fun initialStates(combat: CombatProfile?, heading: Double, primary: MutableCombat?): Array<MutableCombat>? {
        val assembly = combat?.takeIf(::usesNamedState)?.weaponAssembly ?: return null
        val slots = assembly.slots
        return Array(slots.size) { index ->
            val slot = slots[index]
            val initialHeading = ScreenPlane.normalize(heading + slot.definition.idleDirection)
            if (index == 0) {
                checkNotNull(primary).also {
                    it.turretHeading = initialHeading
                    it.idleBaseHeading = initialHeading
                }
            } else {
                MutableCombat(initialHeading)
            }
        }
    }

    /** All independent aim passes finish before slaves and the declaration-ordered fire pass. */
    fun advance(
        unit: MutableUnit,
        frame: NamedWeaponFrame,
        fire: (MutableUnit, MutableCombat, CombatProfile, Double, NamedWeaponDefinition, Int) -> Unit,
    ) {
        val combatProfile = checkNotNull(unit.definition.combat)
        val assembly = combatProfile.weaponAssembly
        val slots = assembly.slots
        val parentIndices = assembly.parentIndices
        val slotCount = slots.size
        frame.prepareTargets(slotCount)
        val actorId = checkNotNull(unit.objectId)
        val states = checkNotNull(unit.namedWeaponSlots)
        val mainNanoTurret = unit.definition.builder?.mainNanoTurret
        // BuildingWork turns the arm before combat. Neither slave pass may undo that turn.
        val workArm = if (mainNanoTurret == null) null else when (unit.headTask?.kind) {
            UnitTaskKind.BUILD, UnitTaskKind.CONSTRUCT, UnitTaskKind.RECLAIM -> mainNanoTurret
            else -> null
        }
        val noTargetsAvailable = frame.primary == null && frame.pendingScan == null && frame.candidates.isEmpty()
        var anyTarget = false
        var anyWarmup = false
        var anySlave = false
        for (i in 0 until slotCount) {
            val slot = slots[i]
            val definition = slot.definition
            val state = states[i]
            state.aimReady = false
            if (state.warmup > 0.0) anyWarmup = true
            val weapon = slot.profile
            if (definition.idleSweep != null && definition.resetTurret) {
                val parentIdx = parentIndices[i]
                val base = if (parentIdx >= 0) states[parentIdx].turretHeading else unit.heading
                state.idleBaseHeading = ScreenPlane.normalize(base + definition.idleDirection)
            }
            OrdinaryWeapon.idle(frame.worldSeed, frame.counter, actorId, unit, frame.delta, state, weapon)
            if (mainNanoTurret != null && definition.name == mainNanoTurret) {
                state.targetId = null
                idleSlot(unit, assembly, slot, state, frame.delta)
                continue
            }
            if (definition.slave) {
                anySlave = true
                continue
            }
            val target = if (noTargetsAvailable) null else {
                targetSlot(unit, i, definition, state, frame.primary, frame, frame.players, frame.map)
            }
            frame.select(i, target)
            if (state.targetId != target?.unitId) {
                state.targetId = target?.unitId
                if (target != null && target === frame.manual) {
                    OrdinaryWeapon.refreshOffset(frame.worldSeed, frame.counter, actorId, unit, target, state)
                }
            }
            if (target == null) idleSlot(unit, assembly, slot, state, frame.delta) else anyTarget = true
        }
        if (!anyTarget) {
            if (anySlave) {
                for (i in 0 until slotCount) {
                    if (!slots[i].definition.slave || slots[i].definition.name == workArm) continue
                    val state = states[i]
                    state.targetId = null
                    state.turretHeading = states[parentIndices[i]].turretHeading
                    state.aimReady = false
                }
            }
            if (anyWarmup) {
                val currentStates = checkNotNull(unit.namedWeaponSlots)
                for (i in 0 until slotCount) {
                    val definition = slots[i].definition
                    val state = currentStates[i]
                    state.warmup = maxOf(0.0, state.warmup - definition.warmupCallDownRate * frame.delta)
                }
            }
            return
        }
        val rotateWithBody = combatProfile.rotateWithBody
        val hasBeamOffsets = frame.beamOffsets.isNotEmpty()
        for (i in 0 until slotCount) {
            val slot = slots[i]
            val definition = slot.definition
            if (definition.slave) continue
            val state = states[i]
            val target = frame.target(i, state) ?: continue
            val weapon = slot.profile
            if (weapon.projectile.beam != null || weapon.projectile.damageModifiers.effects?.flight?.course?.changeAim == true) {
                state.offset = if (hasBeamOffsets) frame.beamOffsets[definition.name] ?: Position(0.0, 0.0) else Position(0.0, 0.0)
            }
            if (weapon.idleSweep != null ||
                (definition.resetTurret && unit.amphibiousState == null && (rotateWithBody || unit.definition.building == null))
            ) {
                state.idleHold = maxOf(state.idleHold, 70f)
                if (weapon.idleSweep != null) state.idleBaseHeading = state.turretHeading
            }
            val residual = if (definition.firing?.fixed == true) OrdinaryWeapon.fixedAim(unit, target, frame.delta, state)
            else OrdinaryWeapon.aim(unit, target, frame.delta, state, weapon) {
                pivotSlot(unit, assembly, slot, state)
            }
            state.aimReady = kotlin.math.abs(residual) < definition.aimMaxAngle
        }
        // The aim pass completes for every independent weapon before any slave reads its parent.
        for (i in 0 until slotCount) {
            val definition = slots[i].definition
            if (!definition.slave || definition.name == workArm) continue
            val state = states[i]
            val parentIdx = parentIndices[i]
            val parent = states[parentIdx]
            val target = frame.target(parentIdx, parent)?.takeIf {
                qualifies(unit, it, definition, frame.players, frame.map, slotIndex = i)
            }
            frame.select(i, target)
            state.targetId = target?.unitId
            state.turretHeading = parent.turretHeading
            state.aimReady = target != null && parent.aimReady
        }
        var active = false
        for (i in 0 until slotCount) {
            val slot = slots[i]
            val definition = slot.definition
            val state = states[i]
            val target = frame.target(i, state) ?: continue
            if (!CombatTargetQuery.allowed(definition, target, frame.slots)) continue
            if (definition.firing?.passive == false && frame.manual !== target) continue
            if (!state.aimReady || !qualifies(unit, target, definition, frame.players, frame.map, slotIndex = i)) continue
            if (!WeaponEnergy.canFire(unit, definition.energyUsage)) continue
            val weapon = slot.profile
            if (state.cooldown == 0.0) active = true
            if (definition.warmupNoReset) {
                state.warmup = if (state.warmup < definition.warmup) state.warmup + frame.delta else definition.warmup
            }
            if (state.cooldown != 0.0 || !definition.canShoot) continue
            if (!definition.warmupNoReset && state.warmup < definition.warmup) {
                state.warmup += frame.delta
                continue
            }
            val delay = effectiveDelay(definition, state)
            if (!definition.warmupNoReset) state.warmup = 0.0
            fire(target, state, weapon, delay, definition, i)
            if (!unit.alive || unit.definition.combat !== combatProfile && definition.firing != null) return
        }
        if (!active) {
            val currentStates = checkNotNull(unit.namedWeaponSlots)
            for (i in 0 until slotCount) {
                val definition = slots[i].definition
                val state = currentStates[i]
                state.warmup = maxOf(0.0, state.warmup - definition.warmupCallDownRate * frame.delta)
            }
        }
    }

    /** Called at the old fire boundary after its own cooldown is set, before projectile allocation. */
    fun fired(unit: MutableUnit, definition: NamedWeaponDefinition, slotIndex: Int = -1) {
        val assembly = checkNotNull(unit.definition.combat).weaponAssembly
        val slots = assembly.slots
        val idx = if (slotIndex >= 0) slotIndex else assembly.indexOf(definition.name)
        val states = checkNotNull(unit.namedWeaponSlots)
        val firedCooldown = states[idx].cooldown
        val followers = assembly.followerIndices[idx]
        for (fi in followers.indices) {
            val otherIdx = followers[fi]
            val other = slots[otherIdx].definition
            val otherState = states[otherIdx]
            if (other.shootDelay >= 9000.0 &&
                otherState.cooldown < 9000.0 - (definition.shootDelay * 0.5 - other.warmup)
            ) {
                // Literal 9000 excludes the separate warmup transfer used by effectiveDelay.
                otherState.cooldown = 0.0
            }
        }
        val exclusive = assembly.exclusiveCooldownIndices[idx]
        for (ei in exclusive.indices) {
            val otherState = states[exclusive[ei]]
            if (firedCooldown > otherState.cooldown) otherState.cooldown = firedCooldown
        }
        val parentIdx = assembly.parentIndices[idx]
        if (parentIdx >= 0) {
            val parent = slots[parentIdx].definition
            if (!parent.canShoot && parent.recoil.offset != 0.0) {
                val parentState = states[parentIdx]
                parentState.cooldown = effectiveDelay(parent, parentState)
            }
        }
    }

    fun qualifies(
        unit: MutableUnit,
        target: MutableUnit,
        weapon: NamedWeaponDefinition,
        players: List<Player>,
        map: MapDefinition,
        checkRange: Boolean = true,
        slotIndex: Int = -1,
    ): Boolean {
        if (!CombatTargetQuery.isEnemy(unit, target, players) || !CombatTargetQuery.conditionAllows(unit, target, weapon, map)) return false
        if ((unit.amphibiousState != null || SubmarineMotion.isSubmersible(unit.definition) ||
                unit.definition.transport == com.rustedwarfare.reforge.core.content.TransportProfile.NAUTILUS_SUBMERGED) &&
            !CombatTargetQuery.canAttackAirCategory(unit, target, map)
        ) return false
        if (!CombatTargetQuery.weaponAllows(target, weapon)) return false
        val limit = weapon.limitingAngle
        if (limit != null && limit != -1.0) {
            val heading = if (weapon.attachedTo != null) {
                val assembly = checkNotNull(unit.definition.combat).weaponAssembly
                val parentIdx = if (slotIndex >= 0) assembly.parentIndices[slotIndex] else assembly.indexOf(weapon.attachedTo)
                checkNotNull(unit.namedWeaponSlots)[parentIdx].turretHeading
            } else {
                unit.heading
            }
            val bearing = ScreenPlane.desired(unit.position, target.position)
            if (kotlin.math.abs(ScreenPlane.difference(bearing, heading + weapon.idleDirection)) > limit) return false
        }
        if (!checkRange) return true
        val globalRange = UnitCombat.range(unit)
        val maximum = minOf(globalRange, weapon.maximumRange ?: if (unit.definition.nativeIni) globalRange else DEFAULT_LIMITING_RANGE)
        val distance = ScreenPlane.distanceSquared(unit.position, target.position)
        return distance < globalRange * globalRange && distance <= maximum * maximum &&
            (weapon.minimumRange <= 0.0 || distance >= weapon.minimumRange * weapon.minimumRange)
    }

    private fun targetSlot(
        unit: MutableUnit,
        slotIndex: Int,
        weapon: NamedWeaponDefinition,
        state: MutableCombat,
        primary: MutableUnit?,
        frame: NamedWeaponFrame,
        players: List<Player>,
        map: MapDefinition,
    ): MutableUnit? {
        if (primary != null && CombatTargetQuery.allowed(weapon, primary, frame.slots) && qualifies(unit, primary, weapon, players, map, slotIndex = slotIndex)) return primary
        val combat = unit.definition.combat
        if (combat?.multiTargeting != true || (combat.namedWeapons?.ordered?.size ?: 0) <= 1) return null
        val candidates = frame.fallbackCandidates()
        val prevId = state.targetId
        if (prevId != null) {
            for (i in 0 until candidates.size) {
                val candidate = candidates[i]
                if (candidate.unitId == prevId && CombatTargetQuery.allowed(weapon, candidate, frame.slots) && qualifies(unit, candidate, weapon, players, map, slotIndex = slotIndex)) {
                    return candidate
                }
            }
        }
        val globalRange = UnitCombat.range(unit)
        val maximum = minOf(globalRange, weapon.maximumRange ?: if (unit.definition.nativeIni) globalRange else DEFAULT_LIMITING_RANGE)
        var best = maximum * maximum + 1.0
        val minimum = if (weapon.minimumRange > 0.0) weapon.minimumRange * weapon.minimumRange else -1.0
        var chosen: MutableUnit? = null
        for (i in 0 until candidates.size) {
            val candidate = candidates[i]
            if (!CombatTargetQuery.allowed(weapon, candidate, frame.slots) || !qualifies(unit, candidate, weapon, players, map, slotIndex = slotIndex)) continue
            val distance = ScreenPlane.distanceSquared(unit.position, candidate.position)
            if (distance < best && distance > minimum) {
                chosen = candidate
                best = distance
            }
        }
        return chosen
    }

    fun profile(unit: MutableUnit, weapon: NamedWeaponDefinition) = profile(checkNotNull(unit.definition.combat), weapon)

    fun profile(base: CombatProfile, weapon: NamedWeaponDefinition): CombatProfile =
        base.weaponAssembly.byName.getValue(weapon.name).profile

    fun pivot(unit: MutableUnit, weapon: NamedWeaponDefinition, state: MutableCombat): Position {
        val assembly = checkNotNull(unit.definition.combat).weaponAssembly
        val slot = assembly.byName.getValue(weapon.name)
        return pivotSlot(unit, assembly, slot, state)
    }

    internal fun pivotSlot(unit: MutableUnit, assembly: WeaponAssembly, slot: AssembledWeapon, state: MutableCombat): Position {
        val weapon = slot.definition
        unit.amphibiousState?.let { form ->
            if (slot.index == assembly.bodySlotIndex) return unit.position
            val fold = form.wingFold.toDouble()
            val heading = checkNotNull(unit.namedWeaponSlots)[assembly.bodySlotIndex].turretHeading
            val forward = ScreenPlane.displacement(heading, 7.0 - 5.0 * (fold * 4.0).coerceIn(0.0, 1.0))
            val lateral = (12.0 - 5.0 * (fold * 2.0 - 1.0).coerceIn(0.0, 1.0)) *
                if (weapon.name == "left") -1.0 else 1.0
            val side = ScreenPlane.displacement(heading + 90.0, lateral)
            return Position(unit.position.x + forward.x + side.x, unit.position.y + forward.y + side.y)
        }
        var origin = unit.position
        var heading = unit.heading
        val parentIdx = assembly.parentIndices[slot.index]
        if (parentIdx >= 0) {
            val parentSlot = assembly.slots[parentIdx]
            require(parentIdx != slot.index && parentSlot.definition.attachedTo == null) { "Invalid nested weapon mount" }
            val parentState = checkNotNull(unit.namedWeaponSlots)[parentIdx]
            origin = pivotSlot(unit, assembly, parentSlot, parentState)
            heading = parentState.turretHeading
        }
        return OrdinaryWeapon.pivot(unit, state, slot.profile, origin, heading, effectiveDelay(weapon, state))
    }

    fun effectiveDelay(weapon: NamedWeaponDefinition, state: MutableCombat): Double = weapon.shootDelay +
        if (weapon.warmup == 0.0 || weapon.warmupShootDelayTransfer == 0.0) 0.0
        else -weapon.warmupShootDelayTransfer * (state.warmup / weapon.warmup)

    /** Finite ordinary idle direction, separate from the legacy mech sweep/body animation. */
    private fun idleSlot(unit: MutableUnit, assembly: WeaponAssembly, slot: AssembledWeapon, state: MutableCombat, delta: Double) {
        val weapon = slot.definition
        (weapon.idleSweep ?: slot.profile.idleSweep)?.let { sweep ->
            if (sweep.onlyWhenStationary && OrdinaryWeapon.moving(unit) && weapon.resetTurret) {
                OrdinaryWeapon.turnTo(unit, state.idleBaseHeading, delta, state, slot.profile)
            }
            return
        }
        val shouldReturn = weapon.idleDirectionReversing != null ||
            (weapon.resetTurret && unit.amphibiousState == null &&
                (checkNotNull(unit.definition.combat).rotateWithBody || unit.definition.building == null))
        if (!shouldReturn) return
        if (state.idleHold != 0f) {
            state.idleHold = maxOf(0f, state.idleHold - delta.toFloat())
            return
        }
        val parentIdx = assembly.parentIndices[slot.index]
        val base = if (parentIdx >= 0) checkNotNull(unit.namedWeaponSlots)[parentIdx].turretHeading else unit.heading
        val idle = if (unit.reversing && unit.definition.movement.reverseSpeedPercentage > 0.0) {
            weapon.idleDirectionReversing ?: weapon.idleDirection
        } else {
            weapon.idleDirection
        }
        val heading = ScreenPlane.normalize(base + idle)
        state.idleBaseHeading = heading
        OrdinaryWeapon.turnTo(
            unit,
            heading,
            delta,
            state,
            slot.profile,
            MechMotion.angleDifference(heading, state.turretHeading),
        )
    }

    fun muzzle(unit: MutableUnit, weapon: NamedWeaponDefinition, state: MutableCombat): Position {
        val assembly = checkNotNull(unit.definition.combat).weaponAssembly
        return muzzleSlot(unit, assembly, assembly.byName.getValue(weapon.name), state)
    }

    internal fun muzzleSlot(unit: MutableUnit, assembly: WeaponAssembly, slot: AssembledWeapon, state: MutableCombat): Position {
        if (unit.amphibiousState != null && slot.index != assembly.bodySlotIndex) {
            val base = pivotSlot(unit, assembly, slot, state)
            val forward = ScreenPlane.displacement(checkNotNull(unit.namedWeaponSlots)[assembly.bodySlotIndex].turretHeading, 5.0)
            return Position(base.x + forward.x, base.y + forward.y)
        }
        return OrdinaryWeapon.muzzle(unit, state, slot.profile, pivotSlot(unit, assembly, slot, state))
    }

    fun observation(unit: MutableUnit, weapon: NamedWeaponDefinition, state: MutableCombat): UnitWeaponObservation {
        val assembly = checkNotNull(unit.definition.combat).weaponAssembly
        return observationSlot(unit, assembly, assembly.byName.getValue(weapon.name), state)
    }

    internal fun observationSlot(unit: MutableUnit, assembly: WeaponAssembly, slot: AssembledWeapon, state: MutableCombat) =
        UnitWeaponObservation(
            unit.unitId,
            checkNotNull(unit.objectId),
            state.randomCounter,
            state.offset,
            state.targetId,
            state.angularVelocity,
            pivotSlot(unit, assembly, slot, state),
            muzzleSlot(unit, assembly, slot, state),
            state.cooldown,
            state.oddShot,
            WeaponIdleObservation(
                state.idleBaseHeading,
                state.idleTimer,
                state.idleOffset,
                state.idleDirection,
                state.idleReached,
                state.idleHold,
            ),
            slot.definition.name,
            state.warmup,
            state.turretHeading,
        )
}

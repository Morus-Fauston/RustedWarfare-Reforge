package com.rustedwarfare.reforge.core.sim.combat
import com.rustedwarfare.reforge.core.content.AfterburnProfile
import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.CombatProfile
import com.rustedwarfare.reforge.core.content.CustomBallisticProfile
import com.rustedwarfare.reforge.core.content.FireSoundProfile
import com.rustedwarfare.reforge.core.content.LinearProjectileAcceleration
import com.rustedwarfare.reforge.core.content.NamedWeaponDefinition
import com.rustedwarfare.reforge.core.content.ScoutPayloadStage
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Combat weapons, target acquisition, firing, point defense, and interception launch.
 * Projectile stepping, retargeting, area/splash damage, and death settlement live in
 * [CombatProjectileSettlement]. Depends strictly on [StepRuntimeAccess].
 */
internal class CombatSimulation(private val runtime: StepRuntimeAccess) {
    private var cachedTeamsPlayers: List<Player>? = null
    private var cachedTeamsByPlayer: Map<String, String?> = emptyMap()
    private var stepOwnerBounds: MutableMap<String, DoubleArray>? = null
    private var stepInitialUnitCount: Int = -1
    private val stepOwnerBoundsScratch = HashMap<String, DoubleArray>(16)
    private val namedWeaponCandidateScratch = ArrayList<MutableUnit>(32)
    private val beamOffsetsScratch = HashMap<String, Position>(4)
    private var reusableNamedWeaponFrame: NamedWeaponFrame? = null
    private var activeNamedWeaponActor: MutableUnit? = null
    private val preboundNamedWeaponFire: (MutableUnit, MutableCombat, CombatProfile, Double, NamedWeaponDefinition, Int) -> Unit =
        { target, state, weapon, delay, definition, slotIndex ->
            fireWeapon(checkNotNull(activeNamedWeaponActor), target, state, weapon, delay, definition, slotIndex)
        }
    private val settlement = CombatProjectileSettlement(runtime, this)

    internal companion object {
        val UNIT_KEY_COMPARATOR: Comparator<MutableUnit> = Comparator { a, b -> a.updateKey.compareTo(b.updateKey) }
    }

    internal fun untrackInFlightNuke(projectile: MutableProjectile) {
        if (projectile.countedAsInFlightNuke) {
            projectile.countedAsInFlightNuke = false
            runtime.currentStepState.inFlightNuclearCount--
        }
    }

    internal fun beginStepOwnerBounds(units: Collection<MutableUnit>): Set<String> {
        val bounds = stepOwnerBoundsScratch
        for (box in bounds.values) {
            box[0] = Double.POSITIVE_INFINITY
            box[1] = Double.NEGATIVE_INFINITY
            box[2] = Double.POSITIVE_INFINITY
            box[3] = Double.NEGATIVE_INFINITY
        }
        val activeOwners = HashSet<String>(bounds.size * 2 + 4)
        for (u in units) {
            if (!u.alive || u.carriedBy != null || u.health == null) continue
            val own = u.ownerPlayerId
            activeOwners.add(own)
            val box = bounds[own] ?: DoubleArray(4).also {
                it[0] = Double.POSITIVE_INFINITY
                it[1] = Double.NEGATIVE_INFINITY
                it[2] = Double.POSITIVE_INFINITY
                it[3] = Double.NEGATIVE_INFINITY
                bounds[own] = it
            }
            val ux = u.position.x
            val uy = u.position.y
            if (ux < box[0]) box[0] = ux
            if (ux > box[1]) box[1] = ux
            if (uy < box[2]) box[2] = uy
            if (uy > box[3]) box[3] = uy
        }
        // Drop stale owners with no live units this step so empty boxes never hold +Inf/-Inf
        if (bounds.size > activeOwners.size) {
            bounds.keys.retainAll(activeOwners)
        }
        stepOwnerBounds = bounds
        stepInitialUnitCount = units.size
        return bounds.keys
    }

    /**
     * Incrementally expands [stepOwnerBounds] for a displaced or newly spawned unit instead of
     * nulling the whole map for the remainder of the step.
     */
    internal fun expandStepOwnerBounds(ownerPlayerId: String, position: Position) {
        val bounds = stepOwnerBounds ?: return
        val box = bounds[ownerPlayerId] ?: DoubleArray(4).also {
            it[0] = position.x
            it[1] = position.x
            it[2] = position.y
            it[3] = position.y
            bounds[ownerPlayerId] = it
            return
        }
        val ux = position.x
        val uy = position.y
        if (ux < box[0]) box[0] = ux
        if (ux > box[1]) box[1] = ux
        if (uy < box[2]) box[2] = uy
        if (uy > box[3]) box[3] = uy
    }

    internal fun endStepOwnerBounds() {
        stepOwnerBounds = null
        stepInitialUnitCount = -1
    }

    internal fun resetCaches() {
        cachedTeamsPlayers = null
        cachedTeamsByPlayer = emptyMap()
        stepOwnerBounds = null
        stepInitialUnitCount = -1
        stepOwnerBoundsScratch.clear()
        namedWeaponCandidateScratch.clear()
        beamOffsetsScratch.clear()
        reusableNamedWeaponFrame = null
        activeNamedWeaponActor = null
        settlement.resetCaches()
    }

    /**
     * Fast coarse hostile AABB rejection check shared by [CombatSimulation] and [TacticalTaskDriver].
     * Returns `true` conservatively whenever bounds are unavailable or unit count grew via an untracked path.
     */
    internal fun hasHostileOwnerBoxInRange(
        actorOwnerId: String,
        actorTeamId: String?,
        center: Position,
        rangeWithMargin: Double,
        players: List<Player>,
    ): Boolean {
        val ownerBoxes = stepOwnerBounds ?: return true
        if (runtime.currentStepState.units.size != stepInitialUnitCount) return true
        val cx = center.x
        val cy = center.y
        val teams = if (actorTeamId != null) teamsByPlayer(players) else emptyMap()
        for ((otherOwner, box) in ownerBoxes) {
            if (otherOwner == actorOwnerId) continue
            if (actorTeamId != null && teams[otherOwner] == actorTeamId) continue
            if (cx >= box[0] - rangeWithMargin && cx <= box[1] + rangeWithMargin &&
                cy >= box[2] - rangeWithMargin && cy <= box[3] + rangeWithMargin
            ) {
                return true
            }
        }
        return false
    }

    internal fun isStepOwnerBoundsActiveForTest(): Boolean = stepOwnerBounds != null

    internal fun teamsByPlayer(players: List<Player>): Map<String, String?> {
        if (cachedTeamsPlayers !== players) {
            cachedTeamsPlayers = players
            val map = HashMap<String, String?>(players.size * 2 + 2)
            for (player in players) map[player.playerId] = player.teamId
            cachedTeamsByPlayer = map
        }
        return cachedTeamsByPlayer
    }

    internal fun registerProjectile(projectile: MutableProjectile) {
        projectile.alive = true
        val step = runtime.currentStepState
        step.projectiles.add(projectile)
        if (projectile.nuclearTarget != null && ProjectileInterception.isInFlight(projectile)) {
            if (!projectile.countedAsInFlightNuke) {
                projectile.countedAsInFlightNuke = true
                step.inFlightNuclearCount++
            }
        }
        if (projectile.beam) {
            step.activeBeamsBySource.getOrPut(projectile.sourceUnitId) { linkedMapOf() }[projectile.sourceWeaponName ?: ""] = projectile
        }
        if (!projectile.instant && !projectile.nonDeflectable) {
            step.interceptableDirty = true
        }
    }

    internal fun retireProjectile(projectile: MutableProjectile): Boolean {
        if (!projectile.alive) return false
        projectile.alive = false
        untrackInFlightNuke(projectile)
        val step = runtime.currentStepState
        if (projectile.beam) {
            val map = step.activeBeamsBySource[projectile.sourceUnitId]
            if (map != null) {
                map.remove(projectile.sourceWeaponName ?: "")
                if (map.isEmpty()) step.activeBeamsBySource.remove(projectile.sourceUnitId)
            }
        }
        if (!projectile.instant && !projectile.nonDeflectable) {
            step.interceptableDirty = true
        }
        return true
    }

    internal fun compactProjectiles() {
        val list = runtime.currentStepState.projectiles
        var write = 0
        for (read in list.indices) {
            val projectile = list[read]
            if (projectile.alive) {
                if (write != read) list[write] = projectile
                write++
            }
        }
        if (write < list.size) {
            list.subList(write, list.size).clear()
            runtime.currentStepState.interceptableDirty = true
        }
    }

    private fun ensureInterceptableIndex(): InterceptableProjectileIndex {
        val step = runtime.currentStepState
        val index = step.interceptableIndex ?: InterceptableProjectileIndex().also { step.interceptableIndex = it }
        if (index.needsRebuild(step.projectiles, step.interceptableDirty)) {
            index.rebuild(step.projectiles)
            step.interceptableDirty = false
        }
        return index
    }

    fun retainedPatrolTarget(unit: MutableUnit): MutableUnit? {
        val oldId = unit.primaryCombatTargetId ?: return null
        val input = checkNotNull(runtime.currentScenario)
        val target = runtime.currentStepState.units[oldId]?.takeIf {
            CombatTargetQuery.isEnemy(unit, it, input.players) &&
                CombatTargetQuery.canAttackAirCategory(unit, it, input.map) &&
                runtime.isVisibleTo(unit.ownerPlayerId, it.position, it.nativeTransportPlacement)
        }
        val range = maxOf(UnitCombat.range(unit).toFloat() + 110f, 190f)
        if (target != null && CombatTargetQuery.patrolDistanceSquared(unit, target) < range * range) return target
        unit.primaryCombatTargetId = null
        unit.cancelRoute()
        unit.lastAttackPathAttemptStep = null
        return null
    }

    fun acquirePatrolTarget(unit: MutableUnit): MutableUnit? {
        val input = checkNotNull(runtime.currentScenario)
        val searchRange = maxOf(UnitCombat.range(unit).toFloat() + 110f, 190f).toDouble() + 1.0
        val ownTeam = CombatTargetQuery.teamId(unit, input.players)
        if (!hasHostileOwnerBoxInRange(unit.ownerPlayerId, ownTeam, unit.position, searchRange + 64.0, input.players)) {
            return null
        }
        val vision = runtime.visionFor(unit.ownerPlayerId)
        return CombatTargetQuery.patrolEnemyInSpatialIndex(
            actor = unit,
            spatialIndex = runtime.currentStepState.spatialIndex,
            players = input.players,
            map = input.map,
            vision = vision,
        )
    }

    fun advanceWeaponCooldown(unit: MutableUnit, delta: Double) {
        val slots = unit.namedWeaponSlots
        if (slots != null) {
            for (i in slots.indices) {
                val state = slots[i]
                state.cooldown = if (state.cooldown >= 0.0) maxOf(0.0, state.cooldown - delta)
                else minOf(0.0, state.cooldown + delta)
            }
        } else {
            val state = unit.combat
            if (state != null) state.cooldown = maxOf(0.0, state.cooldown - delta)
        }
    }

    fun regenerateHealth(unit: MutableUnit, delta: Float) {
        val maximum = unit.definition.maximumHealth
        val regeneration = if (unit.immortalTarget && maximum != null) {
            maxOf(unit.definition.selfRegenRate, (maximum * 0.02).toFloat())
        } else {
            unit.definition.selfRegenRate
        }
        if (regeneration == 0f) return
        val checkedMax = checkNotNull(maximum)
        val health = checkNotNull(unit.health)
        if (health >= checkedMax) return
        val restored = health.toFloat() + regeneration * delta
        require(restored.isFinite()) { "HP regeneration must remain finite" }
        unit.health = minOf(checkedMax.toFloat(), restored).toDouble()
    }

    fun updateWeapon(
        unit: MutableUnit,
        delta: Double,
        preferredTarget: MutableUnit? = unit.tacticalCombatTargetId?.let { runtime.currentStepState.units[it] },
        hasAnyHostileOnMap: Boolean = true,
    ) {
        if (unit.immortalTarget || unit.exhibitionPedestal || unit.pacifistShowcase) return
        val attachmentParent = unit.attachment?.let { runtime.currentStepState.units[it.parentId] }
        if (attachmentParent != null && (attachmentParent.immortalTarget || attachmentParent.exhibitionPedestal || attachmentParent.pacifistShowcase)) {
            return
        }
        if (unit.namedWeaponSlots != null) {
            updateNamedWeapons(unit, delta, preferredTarget, hasAnyHostileOnMap)
            return
        }
        val state = unit.combat ?: return
        val weapon = checkNotNull(UnitCombat.profile(unit))
        val input = checkNotNull(runtime.currentScenario)
        val contract = checkNotNull(input.combatContract)
        val actorId = checkNotNull(unit.objectId)
        OrdinaryWeapon.idle(contract.worldSeed, runtime.currentStepState.combatFrame, actorId, unit, delta)
        val ownerBoxes = stepOwnerBounds
        if (ownerBoxes != null && !hasAnyHostileOnMap && unit.headTask?.kind != UnitTaskKind.PATROL &&
            unit.attackCommand == null && preferredTarget == null && state.targetId == null
        ) {
            return
        }
        if (ownerBoxes != null && runtime.currentStepState.units.size == stepInitialUnitCount &&
            unit.headTask?.kind != UnitTaskKind.PATROL && unit.attackCommand == null &&
            preferredTarget == null && state.targetId == null
        ) {
            val range = UnitCombat.range(unit) + 64.0
            val ux = unit.position.x
            val uy = unit.position.y
            val ownId = unit.ownerPlayerId
            val ownTeam = CombatTargetQuery.teamId(unit, input.players)
            val teams = if (ownTeam != null) teamsByPlayer(input.players) else emptyMap()
            var anyHostileBoxInRange = false
            for ((otherOwner, box) in ownerBoxes) {
                if (otherOwner == ownId) continue
                if (ownTeam != null && teams[otherOwner] == ownTeam) continue
                if (ux >= box[0] - range && ux <= box[1] + range && uy >= box[2] - range && uy <= box[3] + range) {
                    anyHostileBoxInRange = true
                    break
                }
            }
            if (!anyHostileBoxInRange) return
        }
        val vision = runtime.visionFor(unit.ownerPlayerId)
        fun eligible(target: MutableUnit) =
            CombatTargetQuery.canEngageTarget(unit, target, input.players, input.map, vision)
        fun inRange(target: MutableUnit) = ScreenPlane.distanceSquared(unit.position, target.position) <
            weapon.attackRange * weapon.attackRange
        val manual = unit.attackCommand
        val manualTarget = manual?.let { runtime.currentStepState.units[it.targetUnitId]?.takeIf { candidate -> eligible(candidate) && inRange(candidate) } }
        val patrol = unit.tasks.firstOrNull()?.kind == UnitTaskKind.PATROL
        val target = if (patrol) {
            state.patrolSearchTimer = maxOf(0f, state.patrolSearchTimer - delta.toFloat())
            state.patrolDispatchTimer = maxOf(0f, state.patrolDispatchTimer - delta.toFloat())
            var retained = retainedPatrolTarget(unit)
            val range = weapon.attackRange.toFloat()
            val interval = 20f + unit.position.x.toFloat() % 5f + unit.position.y.toFloat() % 5f
            if ((retained == null || CombatTargetQuery.patrolDistanceSquared(unit, retained) >= range * range) && state.patrolSearchTimer == 0f) {
                state.patrolSearchTimer = interval
                retained = acquirePatrolTarget(unit) ?: retained
                state.targetId = retained?.unitId
                if (retained != null) state.patrolDispatchTimer = 0f
            }
            if (retained != null && state.patrolDispatchTimer == 0f) state.patrolDispatchTimer = interval
            retained?.takeIf(::inRange)
        } else {
            manualTarget
                ?: preferredTarget?.takeIf { eligible(it) && inRange(it) }
                ?: runtime.currentStepState.units[state.targetId]?.takeIf { eligible(it) && inRange(it) }
                ?: CombatTargetQuery.nearestEnemyInSpatialIndex(unit, runtime.currentStepState.spatialIndex, input.players, input.map, vision)
        }
        if (target == null) {
            if (!patrol) state.targetId = null
            return
        }
        if (state.targetId != target.unitId) {
            state.targetId = target.unitId
            if (target === manualTarget) OrdinaryWeapon.refreshOffset(contract.worldSeed, runtime.currentStepState.combatFrame, actorId, unit, target)
        }
        val singleNamed = weapon.namedWeapons?.ordered?.singleOrNull()
        if (weapon.idleSweep != null ||
            (singleNamed?.resetTurret != false && unit.amphibiousState == null &&
                (weapon.rotateWithBody || unit.definition.building == null))
        ) {
            state.idleHold = maxOf(state.idleHold, 70f)
            if (weapon.idleSweep != null) state.idleBaseHeading = state.turretHeading
        }
        val residual = OrdinaryWeapon.aim(unit, target, delta)
        if (state.cooldown > 0.0 || kotlin.math.abs(residual) >= 5.0 || !WeaponEnergy.canFire(unit, weapon.energyUsage)) return
        fireWeapon(unit, target, state, weapon)
    }

    private fun updateNamedWeapons(
        unit: MutableUnit,
        delta: Double,
        preferredTarget: MutableUnit?,
        hasAnyHostileOnMap: Boolean = true,
    ) {
        val input = checkNotNull(runtime.currentScenario)
        val contract = checkNotNull(input.combatContract)
        val globalRange = UnitCombat.range(unit)
        val patrol = unit.tasks.firstOrNull()?.kind == UnitTaskKind.PATROL
        val ownerBoxes = stepOwnerBounds
        val skipSpatialScan = !patrol && preferredTarget == null && unit.attackCommand == null &&
            ownerBoxes != null && (
                !hasAnyHostileOnMap || (
                    runtime.currentStepState.units.size == stepInitialUnitCount && run {
                        val range = globalRange + 64.0
                        val ux = unit.position.x
                        val uy = unit.position.y
                        val ownId = unit.ownerPlayerId
                        val ownTeam = CombatTargetQuery.teamId(unit, input.players)
                        val teams = if (ownTeam != null) teamsByPlayer(input.players) else emptyMap()
                        var anyHostileBoxInRange = false
                        for ((otherOwner, box) in ownerBoxes) {
                            if (otherOwner == ownId) continue
                            if (ownTeam != null && teams[otherOwner] == ownTeam) continue
                            if (ux >= box[0] - range && ux <= box[1] + range && uy >= box[2] - range && uy <= box[3] + range) {
                                anyHostileBoxInRange = true
                                break
                            }
                        }
                        !anyHostileBoxInRange
                    }
                )
            )
        val vision = runtime.visionFor(unit.ownerPlayerId)
        val scratch = namedWeaponCandidateScratch
        scratch.clear()
        try {
            if (!skipSpatialScan) {
                val actorOwner = unit.ownerPlayerId
                val actorTeam = CombatTargetQuery.teamId(unit, input.players)
                val maxBoxRange = globalRange + 1e-6
                val maxRangeSq = maxBoxRange * maxBoxRange
                runtime.currentStepState.spatialIndex.forEachInAllLayersCenterBoxUnordered(unit.position, maxBoxRange) { candidate ->
                    if (!candidate.alive || candidate.carriedBy != null || candidate.health == null) return@forEachInAllLayersCenterBoxUnordered
                    if (candidate.ownerPlayerId == actorOwner) return@forEachInAllLayersCenterBoxUnordered
                    if (actorTeam != null && CombatTargetQuery.teamId(candidate, input.players) == actorTeam) return@forEachInAllLayersCenterBoxUnordered
                    if (ScreenPlane.distanceSquared(unit.position, candidate.position) > maxRangeSq) return@forEachInAllLayersCenterBoxUnordered
                    if (!CombatTargetQuery.isVisibleInVision(candidate, input.map, vision)) return@forEachInAllLayersCenterBoxUnordered
                    scratch.add(candidate)
                }
                if (scratch.size > 1) {
                    scratch.sortWith(UNIT_KEY_COMPARATOR)
                }
            }
            fun globalEligible(target: MutableUnit) =
                CombatTargetQuery.canEngageTarget(unit, target, input.players, input.map, vision) &&
                    ScreenPlane.distanceSquared(unit.position, target.position) < globalRange * globalRange
            val manual = unit.attackCommand?.let { runtime.currentStepState.units[it.targetUnitId]?.takeIf(::globalEligible) }
                ?: preferredTarget?.takeIf(::globalEligible)
            val primary = if (patrol) {
                val clock = checkNotNull(unit.combat)
                clock.patrolSearchTimer = maxOf(0f, clock.patrolSearchTimer - delta.toFloat())
                clock.patrolDispatchTimer = maxOf(0f, clock.patrolDispatchTimer - delta.toFloat())
                var retained = retainedPatrolTarget(unit)
                val range = globalRange.toFloat()
                val interval = 20f + unit.position.x.toFloat() % 5f + unit.position.y.toFloat() % 5f
                if ((retained == null || CombatTargetQuery.patrolDistanceSquared(unit, retained) >= range * range) && clock.patrolSearchTimer == 0f) {
                    clock.patrolSearchTimer = interval
                    retained = acquirePatrolTarget(unit) ?: retained
                    unit.primaryCombatTargetId = retained?.unitId
                    if (retained != null) clock.patrolDispatchTimer = 0f
                }
                if (retained != null && clock.patrolDispatchTimer == 0f) clock.patrolDispatchTimer = interval
                retained?.takeIf(::globalEligible)
            } else {
                (manual ?: runtime.currentStepState.units[unit.sharedWeaponTargetId]?.takeIf(::globalEligible)
                    ?: if (scratch.isEmpty()) null else CombatTargetQuery.nearestEnemy(unit, scratch, input.players, input.map, vision = null)).also {
                    unit.sharedWeaponTargetId = it?.unitId
                }
            }
            val weaponCandidates: List<MutableUnit> = if (patrol && unit.primaryCombatTargetId == null) emptyList() else scratch
            val unitBeams = runtime.currentStepState.activeBeamsBySource[unit.unitId]
            val beamOffsets: Map<String, Position> = if (unitBeams.isNullOrEmpty()) {
                emptyMap()
            } else {
                beamOffsetsScratch.clear()
                for ((name, beam) in unitBeams) {
                    if (beam.alive && name.isNotEmpty()) beamOffsetsScratch[name] = beam.offset
                }
                beamOffsetsScratch
            }
            val frame = reusableNamedWeaponFrame?.reset(
                worldSeed = contract.worldSeed,
                counter = runtime.currentStepState.combatFrame,
                delta = delta,
                players = input.players,
                units = runtime.currentStepState.units,
                candidates = weaponCandidates,
                primary = primary,
                manual = manual,
                map = input.map,
                beamOffsets = beamOffsets,
            ) ?: NamedWeaponFrame(
                contract.worldSeed,
                runtime.currentStepState.combatFrame,
                delta,
                input.players,
                runtime.currentStepState.units,
                weaponCandidates,
                primary,
                manual,
                input.map,
                beamOffsets,
            ).also { reusableNamedWeaponFrame = it }
            val prevActor = activeNamedWeaponActor
            activeNamedWeaponActor = unit
            try {
                NamedWeaponRuntime.advance(unit, frame, preboundNamedWeaponFire)
            } finally {
                activeNamedWeaponActor = prevActor
                frame.clearReferences()
                beamOffsetsScratch.clear()
            }
        } finally {
            scratch.clear()
        }
    }

    internal fun emitWorldSound(sound: FireSoundProfile?, position: Position) {
        if (sound == null) return
        runtime.currentStepState.pendingSoundTriggers +=
            SoundTriggerObservation(sound.eventId, position, sound.volume, sound.pitch)
    }

    internal fun emitWorldSound(eventId: String, position: Position, volume: Float, pitch: Float = 1f) {
        runtime.currentStepState.pendingSoundTriggers +=
            SoundTriggerObservation(eventId, position, volume, pitch)
    }

    private fun fireWeapon(
        unit: MutableUnit,
        target: MutableUnit,
        state: MutableCombat,
        weapon: CombatProfile,
        effectiveDelay: Double = weapon.shootDelay,
        definition: NamedWeaponDefinition? = null,
        slotIndex: Int = -1,
    ) {
        val contract = checkNotNull(runtime.currentScenario?.combatContract)
        val actorId = checkNotNull(unit.objectId)
        WeaponEnergy.consume(unit, definition?.energyUsage ?: weapon.energyUsage)
        state.cooldown = effectiveDelay
        definition?.let { NamedWeaponRuntime.fired(unit, it, slotIndex) }
        val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
        val capturedOffset = if (bomber) Position(0.0, 0.0) else state.offset
        weapon.projectile.missile?.let { missile ->
            val id = runtime.allocateObjectId()
            val missileAppearance = ProjectileAppearance.fromDescriptor(weapon.projectile.appearance, ProjectileAppearance.STANDARD)
            val projectile = MutableProjectile(
                id,
                unit.unitId,
                target.unitId,
                Position(unit.position.x.toFloat().toDouble(), unit.position.y.toFloat().toDouble()),
                90.0,
                weapon.projectile.life,
                capturedOffset,
                0f,
                weapon.projectile.speed,
                weapon.projectile.directDamage,
                deflectionHealth = weapon.projectile.deflectionHealth,
                nonDeflectable = weapon.projectile.nonDeflectable,
                missile = missile,
                sourceWeaponName = definition?.name,
                appearance = missileAppearance,
                sourceOwnerId = unit.ownerPlayerId,
                hitSound = weapon.projectile.hitSound,
            )
            registerProjectile(projectile)
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("born", projectileObservation(projectile))
            emitWorldSound(weapon.fireSound, projectile.position)
            OrdinaryWeapon.refreshOffset(contract.worldSeed, runtime.currentStepState.combatFrame, actorId, unit, target, state)
            runtime.currentStepState.pendingEvents += Event("projectile-fired", unit.unitId)
            return
        }
        val muzzle = if (definition == null) OrdinaryWeapon.muzzle(unit, state, weapon)
        else NamedWeaponRuntime.muzzle(unit, definition, state)
        require(muzzle.x.isFinite() && muzzle.y.isFinite()) { "Projectile muzzle must remain finite" }
        val isBeamShot = weapon.projectile.beam != null || (weapon.projectile.instant && weapon.projectile.laserEffect)
        if (isBeamShot) {
            val beamKey = definition?.name ?: ""
            var previous = runtime.currentStepState.activeBeamsBySource[unit.unitId]?.get(beamKey)?.takeIf { it.alive }
            if (previous != null && (weapon.projectile.beam == null || (weapon.projectile.instantReuseLast && previous.targetUnitId != target.unitId))) {
                if (retireProjectile(previous)) {
                    runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("expired", projectileObservation(previous))
                }
                previous = null
            }
            state.randomCounter = (state.randomCounter.toLong() + 1L + actorId).toInt()
            val beamPhase = previous?.scatter ?: (
                OrdinaryWeapon.sample(contract.worldSeed, runtime.currentStepState.combatFrame, actorId, unit, state.randomCounter, 0, 1000, state) * .001f
                ).also { state.randomCounter++ }
            val beamAppearance = ProjectileAppearance.fromDescriptor(weapon.projectile.appearance, ProjectileAppearance.AA_BEAM)
            val beam = previous ?: MutableProjectile(
                runtime.allocateObjectId(),
                unit.unitId,
                target.unitId,
                muzzle,
                state.turretHeading,
                weapon.projectile.life,
                Position(0.0, 0.0),
                beamPhase,
                weapon.projectile.speed,
                weapon.projectile.directDamage,
                unit.height,
                instant = true,
                sourceWeaponName = definition?.name,
                damageModifiers = weapon.projectile.damageModifiers,
                beam = true,
                appearance = beamAppearance,
                sourceOwnerId = unit.ownerPlayerId,
                hitSound = weapon.projectile.hitSound,
                laserEffect = weapon.projectile.laserEffect,
                instantReuseLast = weapon.projectile.instantReuseLast,
                lightning = weapon.projectile.lightning,
            ).also {
                registerProjectile(it)
            }
            beam.targetUnitId = target.unitId
            beam.position = muzzle
            beam.heading = state.turretHeading
            beam.height = unit.height
            beam.remainingLife = weapon.projectile.life
            beam.hitApplied = false
            beam.beamSegment = BeamSegment(
                target.position,
                target.height,
                resourceUnitType = (unit.definition.afterburn?.normalForm ?: unit.typeId)
                    .takeUnless { unit.definition.afterburn == AfterburnProfile.ORIGINAL },
            )
            if (previous == null) emitWorldSound(weapon.fireSound, muzzle)
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation(if (previous == null) "born" else "rearmed", projectileObservation(beam))
            runtime.currentStepState.pendingEvents += Event("projectile-fired", unit.unitId)
            return
        }
        val flame = weapon.projectile.flame
        // Flame emitters advance the shared source counter before release.
        val randomState = if (flame) checkNotNull(unit.combat) else state
        randomState.randomCounter = (randomState.randomCounter.toLong() + 1L + actorId).toInt()
        val id = runtime.allocateObjectId()
        val scatter = if (flame) 0f else OrdinaryWeapon.sample(
            contract.worldSeed,
            runtime.currentStepState.combatFrame,
            actorId,
            unit,
            state.randomCounter,
            0,
            1000,
            state,
        ).also { state.randomCounter++ } * .001f
        val ground = weapon.projectile.ground?.let {
            GroundWeapon.snapshot(unit, target, muzzle, contract.worldSeed, runtime.currentStepState.combatFrame, actorId, randomState, weapon)
        }
        val speed = GroundWeapon.initialSpeed(weapon.projectile, unit, contract.worldSeed, runtime.currentStepState.combatFrame, actorId, randomState)
        val position = if (ground == null && weapon.projectile.ballistic == null) muzzle
        else Position(muzzle.x.toFloat().toDouble(), muzzle.y.toFloat().toDouble())
        val attachmentRetargetMount = if (definition != null && unit.attachment != null && weapon.projectile.retargetOnDeath) {
            val mounts = checkNotNull(unit.definition.combat?.namedWeapons).ordered
            AttachmentRetargetMount(mounts.indexOf(definition).also { check(it >= 0) }, definition)
        } else null
        val fallbackAppearance = when {
            flame -> ProjectileAppearance.MECH_FLAME
            bomber -> if (ground == null) ProjectileAppearance.BOMBER_DEPTH_CHARGE else ProjectileAppearance.BOMBER_BOMB
            unit.attachment != null && weapon.projectile.lightning -> ProjectileAppearance.SPIDER_LIGHTNING
            weapon.projectile.lightning -> ProjectileAppearance.AMPHIBIOUS_LIGHTNING
            unit.definition.submarine == null -> ProjectileAppearance.STANDARD
            UnitLocomotion.isSubmerged(unit) -> ProjectileAppearance.SUBMARINE_TORPEDO
            else -> ProjectileAppearance.SUBMARINE_MISSILE
        }
        val projectile = MutableProjectile(
            id,
            unit.unitId,
            if (ground == null) target.unitId else null,
            position,
            state.turretHeading,
            weapon.projectile.life,
            capturedOffset,
            scatter,
            speed,
            weapon.projectile.directDamage,
            if (ground == null) unit.height else unit.height.toFloat().toDouble(),
            deflectionHealth = weapon.projectile.deflectionHealth,
            instant = weapon.projectile.instant,
            nonDeflectable = weapon.projectile.nonDeflectable,
            ground = ground,
            verticalSpeed = ground?.profile?.initialVerticalSpeed ?: 0f,
            sourceWeaponName = definition?.name,
            acceleration = weapon.projectile.acceleration,
            splash = weapon.projectile.splash,
            retargetOnDeath = weapon.projectile.retargetOnDeath,
            ballistic = weapon.projectile.ballistic,
            lightning = weapon.projectile.lightning,
            damageModifiers = weapon.projectile.damageModifiers,
            sourceOwnerId = unit.ownerPlayerId,
            attachmentRetargetMount = attachmentRetargetMount,
            steering = weapon.projectile.steering,
            endOfLife = weapon.projectile.endOfLife,
            lightningSegment = if (weapon.projectile.lightning) LightningSegment(target.position, target.height) else null,
            appearance = ProjectileAppearance.fromDescriptor(weapon.projectile.appearance, fallbackAppearance),
            hitSound = weapon.projectile.hitSound,
            laserEffect = weapon.projectile.laserEffect,
            instantReuseLast = weapon.projectile.instantReuseLast,
        )
        registerProjectile(projectile)
        runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("born", projectileObservation(projectile))
        emitWorldSound(weapon.fireSound, position)
        OrdinaryWeapon.refreshOffset(contract.worldSeed, runtime.currentStepState.combatFrame, actorId, unit, target, state)
        state.oddShot = !state.oddShot
        runtime.currentStepState.pendingEvents += Event("projectile-fired", unit.unitId)
    }

    fun launchScoutPayload(
        unit: MutableUnit,
        turretName: String,
        target: Position,
        payloadUnitTypeId: String = com.rustedwarfare.reforge.core.content.ScoutBotRules.LAND,
    ) {
        val assembly = checkNotNull(unit.definition.combat).weaponAssembly
        val slot = assembly.byName.getValue(turretName)
        val weapon = checkNotNull(unit.namedWeaponSlots)[slot.index]
        val muzzle = NamedWeaponRuntime.muzzleSlot(unit, assembly, slot, weapon).let { Position(it.x.toFloat().toDouble(), it.y.toFloat().toDouble()) }
        addScoutPayload(
            unit,
            turretName,
            muzzle,
            unit.height.toFloat().toDouble(),
            weapon.turretHeading,
            Position(target.x.toFloat().toDouble(), target.y.toFloat().toDouble()),
            ScoutPayloadStage.MOTHER,
            payloadUnitTypeId,
        )
        runtime.currentStepState.pendingEvents += Event("projectile-fired", unit.unitId)
        val sound = FireSoundProfile.NAVAL_MISSILE
        runtime.currentStepState.pendingSoundTriggers += SoundTriggerObservation(sound.eventId, muzzle, 1f, sound.pitch)
    }

    internal fun addScoutPayload(
        source: MutableUnit,
        weaponName: String,
        position: Position,
        height: Double,
        heading: Double,
        target: Position,
        stage: ScoutPayloadStage,
        payloadUnitTypeId: String,
    ) {
        if (!source.alive) {
            // Dead units share `combat` and `namedWeaponSlots` by reference across StepState.fork.
            // Copy-on-write before mutating `randomCounter` so atomic step rollback never sees dirty state.
            val oldSlots = source.namedWeaponSlots
            if (oldSlots != null) {
                val oldCombat = source.combat
                val clonedCombat = oldCombat?.copy()
                val clonedSlots = Array(oldSlots.size) { i ->
                    val slot = oldSlots[i]
                    if (slot === oldCombat) checkNotNull(clonedCombat) else slot.copy()
                }
                source.combat = clonedCombat
                source.namedWeaponSlots = clonedSlots
            }
        }
        val state = source.requireNamedWeaponSlot(weaponName)
        val contract = checkNotNull(runtime.currentScenario?.combatContract)
        val objectId = checkNotNull(source.objectId)
        val phase = OrdinaryWeapon.sample(contract.worldSeed, runtime.currentStepState.combatFrame, objectId, source, state.randomCounter, 0, 1000, state) * .001f
        state.randomCounter++
        fun spread(axis: Double, salt: Int): Double {
            val value = axis.toFloat() + OrdinaryWeapon.sample(contract.worldSeed, runtime.currentStepState.combatFrame, objectId, source, salt, -500, 500, state) / 100f
            state.randomCounter = (state.randomCounter.toFloat() + value).toInt()
            return value.toDouble()
        }
        val guided = stage.guided
        val destination = if (guided) Position(spread(target.x, 2), spread(target.y, 3)) else target
        val id = runtime.allocateObjectId()
        val shot = MutableProjectile(
            id,
            source.unitId,
            null,
            position,
            ScreenPlane.normalize(heading),
            stage.life,
            Position(0.0, 0.0),
            phase,
            stage.speed,
            if (guided) 123.0 else 0.0,
            height,
            nonDeflectable = guided,
            sourceWeaponName = weaponName,
            acceleration = if (guided) LinearProjectileAcceleration(6.0, .05) else null,
            ballistic = if (guided) CustomBallisticProfile(20f, 50f) else null,
            appearance = ProjectileAppearance.SCOUT_PAYLOAD,
            scoutPayload = ScoutPayload(destination, stage, payloadUnitTypeId),
            sourceOwnerId = source.ownerPlayerId,
        )
        registerProjectile(shot)
        runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("born", projectileObservation(shot))
    }

    fun updatePointDefense(unit: MutableUnit, delta: Double) {
        if (unit.pointDefense == null) return
        val teams = teamsByPlayer(checkNotNull(runtime.currentScenario).players)
        val index = ensureInterceptableIndex()
        val shot = PointDefense.advance(unit, delta, runtime.currentStepState.projectiles, runtime.currentStepState.units, teams, index) ?: return
        emitWorldSound(unit.definition.pointDefense?.fireSound, PointDefense.muzzle(unit))
        runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation(
            "deflected",
            projectileObservation(shot),
            interceptorUnitId = unit.unitId,
        )
    }

    fun updateProjectileInterception(unit: MutableUnit, input: Scenario) {
        val inFlightNukes = runtime.currentStepState.inFlightNuclearCount
        if (inFlightNukes <= 0) return
        val target = ProjectileInterception.target(unit, runtime.currentStepState.projectiles, runtime.currentStepState.units, input.players, inFlightNukes) ?: return
        val id = runtime.allocateObjectId()
        val shot = ProjectileInterception.launch(unit, target, id)
        registerProjectile(shot)
        runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("born", projectileObservation(shot))
        runtime.currentStepState.pendingEvents += Event("projectile-fired", unit.unitId)
        runtime.currentStepState.pendingSoundTriggers += SoundTriggerObservation("reforge:events/nuke-launch", shot.position, .15f)
    }

    fun updateProjectiles(delta: Double, stepStartNextObjectId: Long) =
        settlement.updateProjectiles(delta, stepStartNextObjectId)

    fun processDeath(target: MutableUnit, killerPlayerId: String? = null) =
        settlement.processDeath(target, killerPlayerId)

    fun projectileObservation(projectile: MutableProjectile): ProjectileObservation =
        settlement.projectileObservation(projectile)
}

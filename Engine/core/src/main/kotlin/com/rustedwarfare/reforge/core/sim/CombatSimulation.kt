package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.AfterburnProfile
import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.CombatProfile
import com.rustedwarfare.reforge.core.content.CustomBallisticProfile
import com.rustedwarfare.reforge.core.content.DeathExplosionProfile
import com.rustedwarfare.reforge.core.content.DirectHitTargetKind
import com.rustedwarfare.reforge.core.content.FireSoundProfile
import com.rustedwarfare.reforge.core.content.LinearProjectileAcceleration
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NamedWeaponDefinition
import com.rustedwarfare.reforge.core.content.ProjectileDamageModifiers
import com.rustedwarfare.reforge.core.content.ScoutPayloadStage
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.navigation.*

/**
 * Combat weapons, shields, energy, beams, projectiles, point defense, interception, and death
 * settlement extracted from [SimulationContext] (ENG-P018-001 / ADR-017).
 * Owned exclusively by the parallel Phase VI-B track (`ENG-P019`) after `ENG-P018-001`.
 */
internal class CombatSimulation(private val runtime: StepRuntimeAccess) {
    private var cachedTeamsPlayers: List<Player>? = null
    private var cachedTeamsByPlayer: Map<String, String?> = emptyMap()
    private var stepOwnerBounds: Map<String, DoubleArray>? = null
    private var stepInitialUnitCount: Int = -1
    private val namedWeaponCandidateScratch = ArrayList<MutableUnit>(32)

    private companion object {
        val UNIT_KEY_COMPARATOR: Comparator<MutableUnit> = Comparator { a, b -> a.updateKey.compareTo(b.updateKey) }
    }

    private fun untrackInFlightNuke(projectile: MutableProjectile) {
        if (projectile.countedAsInFlightNuke) {
            projectile.countedAsInFlightNuke = false
            runtime.currentStepState.inFlightNuclearCount--
        }
    }

    internal fun beginStepOwnerBounds(ownerBounds: Map<String, DoubleArray>, initialUnitCount: Int) {
        stepOwnerBounds = ownerBounds
        stepInitialUnitCount = initialUnitCount
    }

    internal fun notifyUnitDisplacedOutsideBounds() {
        stepOwnerBounds = null
    }

    internal fun endStepOwnerBounds() {
        stepOwnerBounds = null
        stepInitialUnitCount = -1
    }

    private fun teamsByPlayer(players: List<Player>): Map<String, String?> {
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

    private fun retireProjectile(projectile: MutableProjectile): Boolean {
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

    private fun compactProjectiles() {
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
        return CombatTargetQuery.patrolEnemy(
            unit,
            runtime.currentStepState.spatialIndex.queryAllLayersCenterBox(unit.position, searchRange),
            input.players,
            { playerId, pos -> runtime.isVisibleTo(playerId, pos) },
            input.map,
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
            updateNamedWeapons(unit, delta, preferredTarget)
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
        if (weapon.idleSweep != null || weapon.rotateWithBody) {
            state.idleHold = maxOf(state.idleHold, 70f)
            if (weapon.idleSweep != null) state.idleBaseHeading = state.turretHeading
        }
        val residual = OrdinaryWeapon.aim(unit, target, delta)
        if (state.cooldown > 0.0 || kotlin.math.abs(residual) >= 5.0 || !WeaponEnergy.canFire(unit, weapon.energyUsage)) return
        fireWeapon(unit, target, state, weapon)
    }

    private fun updateNamedWeapons(unit: MutableUnit, delta: Double, preferredTarget: MutableUnit?) {
        val input = checkNotNull(runtime.currentScenario)
        val contract = checkNotNull(input.combatContract)
        val globalRange = UnitCombat.range(unit)
        val patrol = unit.tasks.firstOrNull()?.kind == UnitTaskKind.PATROL
        val ownerBoxes = stepOwnerBounds
        val skipSpatialScan = !patrol && preferredTarget == null && unit.attackCommand == null &&
            ownerBoxes != null && runtime.currentStepState.units.size == stepInitialUnitCount && run {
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
        val vision = runtime.visionFor(unit.ownerPlayerId)
        val scratch = namedWeaponCandidateScratch
        scratch.clear()
        try {
            if (!skipSpatialScan) {
                val actorOwner = unit.ownerPlayerId
                val actorTeam = CombatTargetQuery.teamId(unit, input.players)
                runtime.currentStepState.spatialIndex.forEachInAllLayersCenterBoxUnordered(unit.position, globalRange + 1e-6) { candidate ->
                    if (!candidate.alive || candidate.carriedBy != null || candidate.health == null) return@forEachInAllLayersCenterBoxUnordered
                    if (candidate.ownerPlayerId == actorOwner) return@forEachInAllLayersCenterBoxUnordered
                    if (actorTeam != null && CombatTargetQuery.teamId(candidate, input.players) == actorTeam) return@forEachInAllLayersCenterBoxUnordered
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
            val beamOffsets = if (unitBeams.isNullOrEmpty()) emptyMap()
            else HashMap<String, Position>(unitBeams.size * 2).apply {
                for ((name, beam) in unitBeams) {
                    if (beam.alive && name.isNotEmpty()) put(name, beam.offset)
                }
            }
            NamedWeaponRuntime.advance(
                unit,
                NamedWeaponFrame(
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
                ),
            ) { target, state, weapon, delay, definition, slotIndex ->
                fireWeapon(unit, target, state, weapon, delay, definition, slotIndex)
            }
        } finally {
            scratch.clear()
        }
    }

    private fun emitWorldSound(sound: FireSoundProfile?, position: Position) {
        if (sound == null) return
        runtime.currentStepState.pendingSoundTriggers +=
            SoundTriggerObservation(sound.eventId, position, sound.volume, sound.pitch)
    }

    private fun emitWorldSound(eventId: String, position: Position, volume: Float, pitch: Float = 1f) {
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

    private fun addScoutPayload(
        source: MutableUnit,
        weaponName: String,
        position: Position,
        height: Double,
        heading: Double,
        target: Position,
        stage: ScoutPayloadStage,
        payloadUnitTypeId: String,
    ) {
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
        )
        registerProjectile(shot)
        runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("born", projectileObservation(shot))
    }

    private fun updateScoutPayload(shot: MutableProjectile, payload: ScoutPayload, delta: Double) {
        if (shot.intercepted) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("intercepted", projectileObservation(shot))
            retireProjectile(shot)
            return
        }
        val hit = payload.stage.guided && BallisticFlight.move(shot, payload.target, 0f, delta)
        shot.age += delta.toFloat()
        if (hit) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("impact", projectileObservation(shot))
            runtime.currentStepState.units[shot.sourceUnitId]?.let { UnitRegistration.scout(runtime.currentStepState, checkNotNull(runtime.currentScenario), it, shot) }
        }
        val expired = shot.remainingLife == 0.0
        if (expired) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("expired", projectileObservation(shot))
            runtime.currentStepState.units[shot.sourceUnitId]?.let { source ->
                val weapon = checkNotNull(shot.sourceWeaponName)
                when (payload.stage) {
                    ScoutPayloadStage.MOTHER -> for (offset in listOf(15.0, -180.0)) {
                        addScoutPayload(source, weapon, shot.position, shot.height, shot.heading + offset, payload.target, ScoutPayloadStage.SPLIT, payload.payloadUnitTypeId)
                    }
                    ScoutPayloadStage.SPLIT ->
                        addScoutPayload(source, weapon, shot.position, shot.height, shot.heading, payload.target, ScoutPayloadStage.FAST_TURN, payload.payloadUnitTypeId)
                    ScoutPayloadStage.FAST_TURN -> Unit
                }
            }
        }
        if (hit || expired) retireProjectile(shot)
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

    fun updateProjectiles(delta: Double, stepStartNextObjectId: Long) {
        val stepState = runtime.currentStepState
        val tempVision = stepState.temporaryVision
        if (tempVision.isNotEmpty()) {
            val updated = ArrayList<TemporaryVision>(tempVision.size)
            val dFloat = delta.toFloat()
            for (i in 0 until tempVision.size) {
                val tv = tempVision[i]
                val rem = tv.remaining - dFloat
                if (rem >= 0f) updated.add(tv.copy(remaining = rem))
            }
            stepState.temporaryVision = if (updated.isEmpty()) emptyList() else updated
        }
        val projectiles = runtime.currentStepState.projectiles
        if (projectiles.isEmpty()) return
        // Retain targets through this step so that a removed target's final pose remains available.
        var hasInterceptor = false
        for (i in 0 until projectiles.size) {
            if (projectiles[i].interception != null) {
                hasInterceptor = true
                break
            }
        }
        val trackedTargets: Map<Long, MutableProjectile> = if (hasInterceptor) {
            HashMap<Long, MutableProjectile>((projectiles.size * 4) / 3 + 2).also { map ->
                for (i in 0 until projectiles.size) {
                    val p = projectiles[i]
                    map[p.objectId] = p
                }
            }
        } else emptyMap()
        // Invariant: projectiles are appended with strictly ascending objectId and compacted in place,
        // so [0, firstBatchEnd) are pre-step projectiles and [firstBatchEnd, secondBatchEnd) are newly
        // spawned projectiles (already strictly sorted by objectId). Zero HashSet, zero sort, zero copy.
        val projectileUpdateLimit = runtime.currentStepState.nextObjectId
        var firstBatchEnd = 0
        while (firstBatchEnd < projectiles.size && projectiles[firstBatchEnd].objectId < stepStartNextObjectId) {
            firstBatchEnd++
        }
        for (i in 0 until firstBatchEnd) {
            updateSingleProjectile(projectiles[i], delta, trackedTargets)
        }
        val secondBatchEnd = projectiles.size
        for (i in firstBatchEnd until secondBatchEnd) {
            val p = projectiles[i]
            if (p.objectId >= projectileUpdateLimit && (p.scoutPayload != null || p.derivedOnExpiry)) continue
            updateSingleProjectile(p, delta, trackedTargets)
        }
        compactProjectiles()
    }

    private fun updateSingleProjectile(projectile: MutableProjectile, delta: Double, trackedTargets: Map<Long, MutableProjectile>) {
        if (!projectile.alive) return
        val scout = projectile.scoutPayload
        if (scout != null) {
            updateScoutPayload(projectile, scout, delta)
            return
        }
        val course = projectile.interception
        if (course != null) {
            updateInterceptor(projectile, course, trackedTargets[course.targetId], delta)
            return
        }
        if (projectile.beam) {
            val sourceUnit = runtime.currentStepState.units[projectile.sourceUnitId]?.takeIf { it.alive && !it.reclaimed && it.carriedBy == null }
            val targetUnit = runtime.currentStepState.units[projectile.targetUnitId]
            if (projectile.instantReuseLast && (sourceUnit == null || targetUnit == null || !targetUnit.alive || targetUnit.reclaimed || targetUnit.carriedBy != null)) {
                projectile.age += delta.toFloat()
                runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("target-ended", projectileObservation(projectile))
                retireProjectile(projectile)
                return
            }
            sourceUnit?.let { source ->
                val name = projectile.sourceWeaponName
                val assembly = source.definition.combat?.weaponAssembly
                val slot = if (name != null && assembly != null) assembly.byName[name] else null
                projectile.position = if (slot != null && assembly != null) {
                    NamedWeaponRuntime.muzzleSlot(source, assembly, slot, checkNotNull(source.namedWeaponSlots)[slot.index])
                } else {
                    OrdinaryWeapon.muzzle(source, checkNotNull(source.combat), checkNotNull(source.definition.combat))
                }
                projectile.height = source.height
            }
            targetUnit?.let { target ->
                val radius = target.definition.radius.toFloat() * .4f
                val x = GroundMath.sin((360f * projectile.scatter + projectile.age) % 360f) * radius
                val y = GroundMath.sin((360f * projectile.scatter + projectile.age * 1.5f) % 360f) * radius
                projectile.offset = Position(x.toDouble(), y.toDouble())
                projectile.beamSegment = BeamSegment(
                    Position(target.position.x + x, target.position.y + y),
                    target.height,
                    resourceUnitType = projectile.beamSegment?.resourceUnitType,
                )
            }
        }
        if ((projectile.lightning || projectile.beam) && projectile.hitApplied) {
            projectile.age += delta.toFloat()
            projectile.remainingLife = maxOf(0.0, projectile.remainingLife - delta)
            if (projectile.remainingLife == 0.0) {
                runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("expired", projectileObservation(projectile))
                retireProjectile(projectile)
            }
            return
        }
        if (projectile.expansion != null) {
            updateDeathExplosion(projectile, delta)
            return
        }
        if (projectile.missile != null && runtime.currentStepState.units[projectile.targetUnitId]?.alive == false) retargetMissile(projectile)
        if (projectile.retargetOnDeath && runtime.currentStepState.units[projectile.targetUnitId]?.alive == false) retargetOrdinaryMissile(projectile)
        val target = runtime.currentStepState.units[projectile.targetUnitId]
        if (target == null && projectile.ground == null && projectile.nuclearTarget == null) {
            projectile.age += delta.toFloat()
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("target-ended", projectileObservation(projectile))
            retireProjectile(projectile)
            return
        }
        if (projectile.nuclearTarget != null && projectile.age == 0f) {
            emitWorldSound("reforge:events/nuke-launch", projectile.position, .27f, .8f)
        }
        val hit = if (projectile.nuclearTarget != null) BallisticFlight.move(projectile, projectile.nuclearTarget, 0f, delta)
        else if (projectile.instant && projectile.ground == null) {
            projectile.remainingLife = maxOf(0.0, projectile.remainingLife - delta)
            true
        } else if (projectile.ground != null) GroundWeapon.move(projectile, delta)
        else if (projectile.missile != null) NativeMissile.move(projectile, checkNotNull(target), delta)
        else if (projectile.ballistic != null) BallisticFlight.move(projectile, checkNotNull(target), delta)
        else OrdinaryWeapon.move(projectile, checkNotNull(target), delta)
        projectile.age += delta.toFloat()
        if (projectile.revealFogPending && (hit || projectile.ballisticReachedApex && projectile.height < 30.0)) {
            revealNuclearFog(projectile)
        }
        if (hit) {
            if (projectile.nuclearTarget != null) {
                projectile.position = projectile.nuclearTarget
                projectile.height = 0.0
                projectile.expansion = AreaExpansion(DeathExplosionProfile(5400f, 250f, 75f, nuclear = true), 75f)
                projectile.hitApplied = true
                untrackInFlightNuke(projectile)
                runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("impact", projectileObservation(projectile))
                runtime.currentStepState.pendingSoundTriggers += SoundTriggerObservation("reforge:events/nuke-explode", projectile.position, 1f)
                updateDeathExplosion(projectile, delta)
                return
            }
            if (projectile.ground != null) applyAreaDamage(projectile)
            val killerOwner = projectile.sourceOwnerId ?: runtime.currentStepState.units[projectile.sourceUnitId]?.ownerPlayerId
            val appliedDamage = if (projectile.ground == null) {
                applyDamage(checkNotNull(target), projectile.damage, projectile.damageModifiers, killerOwner)
            } else null
            if (projectile.splash != null) applyOrdinarySplash(projectile)
            if (projectile.hitSound != null) {
                emitWorldSound(projectile.hitSound, projectile.position)
            } else if (projectile.appearance == ProjectileAppearance.BOMBER_BOMB) {
                emitWorldSound("reforge:events/bomber-impact", projectile.position, .5f)
            }
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("impact", projectileObservation(projectile), appliedDamage)
            projectile.hitApplied = true
            if (!projectile.lightning && !projectile.beam) {
                retireProjectile(projectile)
                if (projectile.remainingLife == 0.0) spawnExpiryPayload(projectile)
            }
        } else if (projectile.remainingLife == 0.0) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("expired", projectileObservation(projectile))
            retireProjectile(projectile)
            spawnExpiryPayload(projectile)
        } else if (projectile.intercepted) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("intercepted", projectileObservation(projectile))
            retireProjectile(projectile)
        }
    }

    private fun spawnExpiryPayload(parent: MutableProjectile) {
        val profile = parent.endOfLife ?: return
        if (parent.intercepted || parent.sourceUnitId !in runtime.currentStepState.units) return
        val id = runtime.allocateObjectId()
        val child = MutableProjectile(
            id,
            parent.sourceUnitId,
            parent.targetUnitId,
            parent.position,
            parent.heading,
            profile.life,
            Position(0.0, 0.0),
            0f,
            profile.speed,
            profile.directDamage,
            parent.height,
            deflectionHealth = profile.deflectionHealth,
            nonDeflectable = profile.nonDeflectable,
            sourceWeaponName = parent.sourceWeaponName,
            acceleration = profile.acceleration,
            splash = profile.splash,
            damageModifiers = profile.damageModifiers,
            appearance = ProjectileAppearance.fromDescriptor(profile.appearance, parent.appearance),
            sourceOwnerId = parent.sourceOwnerId,
            steering = profile.steering,
            hitSound = profile.hitSound,
            derivedOnExpiry = true,
        )
        registerProjectile(child)
        runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("born", projectileObservation(child))
    }

    private fun updateInterceptor(shot: MutableProjectile, course: InterceptionCourse, target: MutableProjectile?, delta: Double) {
        val track = target?.let { course.copy(position = it.position, height = it.height.toFloat()) } ?: course
        shot.interception = track
        val hit = BallisticFlight.move(shot, track.position, track.height, delta)
        shot.age += delta.toFloat()
        if (hit) {
            if (target != null && ProjectileInterception.isInFlight(target) && retireProjectile(target)) {
                target.intercepted = true
                runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation(
                    "intercepted",
                    projectileObservation(target),
                    interceptorUnitId = shot.sourceUnitId,
                )
                runtime.currentStepState.pendingSoundTriggers += SoundTriggerObservation("reforge:events/nuke-intercept", target.position, .8f)
            }
            // The impact call can apply its own expanding area before removal. It has no later area ticks.
            val remaining = maxOf(0f, 75f - delta.toFloat())
            applyGroundArea(
                checkNotNull(shot.sourceOwnerId),
                track.launchTarget,
                0f,
                100f,
                60f,
                60f * (1f - remaining / 75f),
            )
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("impact", projectileObservation(shot))
            retireProjectile(shot)
        } else if (shot.remainingLife == 0.0) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("expired", projectileObservation(shot))
            retireProjectile(shot)
        }
    }

    private fun revealNuclearFog(projectile: MutableProjectile) {
        val source = runtime.currentStepState.units.getValue(projectile.sourceUnitId)
        projectile.revealFogPending = false
        runtime.currentStepState.temporaryVision = runtime.currentStepState.temporaryVision +
            TemporaryVision(source.ownerPlayerId, projectile.position)
    }

    private fun updateDeathExplosion(projectile: MutableProjectile, delta: Double) {
        val area = checkNotNull(projectile.expansion)
        if (area.profile.nuclear && !projectile.hitApplied) {
            if (projectile.revealFogPending) revealNuclearFog(projectile)
            projectile.hitApplied = true
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("impact", projectileObservation(projectile))
            runtime.currentStepState.pendingSoundTriggers += SoundTriggerObservation("reforge:events/nuke-explode", projectile.position, 1f)
        }
        area.remaining = maxOf(0f, area.remaining - delta.toFloat())
        area.radius = area.profile.radius * (1f - area.remaining / area.profile.expandTime)
        projectile.age += delta.toFloat()
        projectile.remainingLife = maxOf(0.0, projectile.remainingLife - delta)
        val source = checkNotNull(runtime.currentStepState.units[projectile.sourceUnitId])
        val teams = teamsByPlayer(checkNotNull(runtime.currentScenario).players)
        val team = teams[source.ownerPlayerId]
        for (target in runtime.currentStepState.spatialIndex.queryAllLayersCenterBox(projectile.position, area.radius.toDouble() + 1.0)) {
            if (!target.alive || target.carriedBy != null || target.health == null || target.unitId in area.hitUnitIds ||
                target.height.toFloat() < -5f && projectile.height.toFloat() >= -2f ||
                !area.profile.nuclear && target.ownerPlayerId != source.ownerPlayerId && team != null &&
                teams[target.ownerPlayerId] == team
            ) continue
            val squared = GroundMath.square(
                projectile.position.x.toFloat(),
                projectile.position.y.toFloat(),
                target.position.x.toFloat(),
                target.position.y.toFloat(),
            )
            require(squared.isFinite()) { "Death area geometry must remain finite" }
            if (squared > area.radius * area.radius) continue
            val distance = GroundMath.sqrt(squared)
            if (distance > area.radius) continue
            area.hitUnitIds += target.unitId
            val falloff = minOf(1f, ((1f - distance / area.profile.radius).toDouble() + .1).toFloat())
            applyDamage(target, (area.profile.damage * falloff).toDouble(), killerPlayerId = source.ownerPlayerId)
        }
        if (area.remaining == 0f) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation(
                if (area.profile.nuclear) "area-ended" else "impact",
                projectileObservation(projectile),
            )
            retireProjectile(projectile)
        }
    }

    private fun retargetMissile(shot: MutableProjectile) {
        val profile = checkNotNull(shot.missile)
        val source = runtime.currentStepState.units[shot.sourceUnitId] ?: return
        if (source.combat == null) return
        val teams = teamsByPlayer(checkNotNull(runtime.currentScenario).players)
        val preferred = runtime.currentStepState.units[source.combat?.targetId]?.takeIf { it.alive }
            ?: runtime.currentStepState.units[source.attackCommand?.targetUnitId]?.takeIf { it.alive }
        val x = shot.position.x.toFloat() + GroundMath.cos(shot.missileRawAz) * profile.retargetForward
        val y = shot.position.y.toFloat() + GroundMath.sin(shot.missileRawAz) * profile.retargetForward
        var nearest = profile.retargetRadius * profile.retargetRadius
        var chosen: MutableUnit? = null
        for (candidate in checkNotNull(runtime.currentStepState.missileTargets).candidates(x, y, profile.retargetRadius, runtime.currentStepState.units)) {
            if (!candidate.alive || candidate.carriedBy != null || candidate.health == null ||
                candidate.ownerPlayerId == source.ownerPlayerId ||
                teams[source.ownerPlayerId]?.let { it == teams[candidate.ownerPlayerId] } == true
            ) continue
            val distance = GroundMath.square(x, y, candidate.position.x.toFloat(), candidate.position.y.toFloat())
            require(distance.isFinite()) { "Missile candidate distance must remain finite" }
            if (distance >= profile.retargetRadius * profile.retargetRadius) continue
            if (chosen == null || distance < nearest || candidate === preferred) {
                chosen = candidate
                nearest = distance
            }
        }
        chosen?.let { shot.targetUnitId = it.unitId }
    }

    private fun retargetOrdinaryMissile(shot: MutableProjectile) {
        val source = runtime.currentStepState.units[shot.sourceUnitId]?.takeIf { it.alive }
        val catalog = source?.definition?.combat?.namedWeapons
        val attachmentMount = shot.attachmentRetargetMount
        val weapon = if (attachmentMount != null) catalog?.ordered?.getOrNull(attachmentMount.index)
        else catalog?.byName?.get(shot.sourceWeaponName) ?: return
        val input = checkNotNull(runtime.currentScenario)
        val owner = source?.ownerPlayerId ?: checkNotNull(shot.sourceOwnerId)
        val forward = ScreenPlane.displacement(shot.heading, 15.0)
        val center = Position(shot.position.x + forward.x, shot.position.y + forward.y)
        require(center.x.isFinite() && center.y.isFinite()) { "Ordinary missile search center must remain finite" }
        val preferred = runtime.currentStepState.units[source?.primaryCombatTargetId]
        var nearest = 120.0 * 120.0
        var chosen: MutableUnit? = null
        for (candidate in runtime.currentStepState.spatialIndex.queryAllLayersCenterBox(center, 121.0)) {
            if (source == null) {
                if (!CombatTargetQuery.isEnemy(owner, candidate, input.players) ||
                    !CombatTargetQuery.weaponAllows(candidate, checkNotNull(attachmentMount).weapon)
                ) continue
            } else {
                val eligible = if (source.definition.attachmentModule?.empty == true) {
                    candidate.definition.attachmentModule?.empty != true && !CombatTargetQuery.isUnderwater(candidate)
                } else CombatTargetQuery.canAttackAirCategory(source, candidate, input.map)
                if (!eligible) continue
                if (weapon == null) {
                    // The old mount index can fall outside the source's new form after a conversion.
                    if (!CombatTargetQuery.isEnemy(source, candidate, input.players)) continue
                } else if (!NamedWeaponRuntime.qualifies(
                        source,
                        candidate,
                        weapon,
                        input.players,
                        input.map,
                        checkRange = false,
                    ) || weapon.attachedTo?.let { parent ->
                        NamedWeaponRuntime.qualifies(
                            source,
                            candidate,
                            checkNotNull(catalog).byName.getValue(parent),
                            input.players,
                            input.map,
                            checkRange = false,
                        )
                    } == false
                ) continue
            }
            val distance = ScreenPlane.distanceSquared(center, candidate.position)
            require(distance.isFinite()) { "Ordinary missile search distance must remain finite" }
            if (distance >= 120.0 * 120.0) continue
            if (distance < nearest || candidate === preferred) {
                chosen = candidate
                nearest = distance
            }
        }
        chosen?.let { shot.targetUnitId = it.unitId }
    }

    private fun applyOrdinarySplash(projectile: MutableProjectile) {
        val profile = checkNotNull(projectile.splash)
        val owner = checkNotNull(projectile.sourceOwnerId)
        val teams = teamsByPlayer(checkNotNull(runtime.currentScenario).players)
        val team = teams[owner]
        val x = projectile.position.x.toFloat()
        val y = projectile.position.y.toFloat()
        val height = projectile.height.toFloat()
        for (target in runtime.currentStepState.spatialIndex.queryAllLayersCenterBox(projectile.position, profile.radius.toDouble() + 1.0)) {
            if (!target.alive || target.carriedBy != null || target.health == null || target.ownerPlayerId == owner ||
                team != null && teams[target.ownerPlayerId] == team
            ) continue
            if (CombatTargetQuery.isFlying(target) != (height >= 5f) ||
                target.height.toFloat() < -5f && height >= -2f
            ) continue
            val squared = GroundMath.square(x, y, target.position.x.toFloat(), target.position.y.toFloat())
            require(squared.isFinite()) { "Ordinary splash geometry must remain finite" }
            if (squared > profile.radius * profile.radius) continue
            val distance = GroundMath.sqrt(squared)
            if (distance > profile.radius) continue
            val falloff = minOf(1f, ((1f - distance / profile.radius).toDouble() + .1).toFloat())
            applyDamage(target, (profile.damage * falloff).toDouble(), projectile.damageModifiers, killerPlayerId = owner)
        }
    }

    private fun applyAreaDamage(projectile: MutableProjectile) {
        val ground = checkNotNull(projectile.ground)
        val profile = ground.profile
        val center = if (profile.resolveAtSnapshot) Position(ground.x.toDouble(), ground.y.toDouble()) else projectile.position
        val height = if (profile.resolveAtSnapshot) ground.height else projectile.height.toFloat()
        val owner = checkNotNull(runtime.currentStepState.units[projectile.sourceUnitId]).ownerPlayerId
        applyGroundArea(owner, center, height, profile.areaDamage, profile.areaRadius, profile.areaRadius)
    }

    private fun applyGroundArea(owner: String, center: Position, height: Float, damage: Float, radius: Float, currentRadius: Float) {
        val teams = teamsByPlayer(checkNotNull(runtime.currentScenario).players)
        val team = teams[owner]
        val x = center.x.toFloat()
        val y = center.y.toFloat()
        for (target in runtime.currentStepState.spatialIndex.queryAllLayersCenterBox(center, currentRadius.toDouble() + 1.0)) {
            if (!target.alive || target.carriedBy != null || target.health == null || target.ownerPlayerId == owner ||
                team != null && teams[target.ownerPlayerId] == team
            ) continue
            if (CombatTargetQuery.isFlying(target) != (height >= 5f) ||
                target.height.toFloat() < -5f && height >= -2f
            ) continue
            val distanceSquared = GroundMath.square(x, y, target.position.x.toFloat(), target.position.y.toFloat())
            require(distanceSquared.isFinite()) { "Area geometry must remain finite" }
            if (distanceSquared > currentRadius * currentRadius) continue
            val distance = GroundMath.sqrt(distanceSquared)
            if (distance > currentRadius) continue
            val falloff = minOf(1f, ((1f - distance / radius).toDouble() + .1).toFloat())
            applyDamage(target, (damage * falloff).toDouble(), killerPlayerId = owner)
        }
    }

    /** Direct and area hits share damage, death, queue refunds and later building-layer removal. */
    private fun applyDamage(
        target: MutableUnit,
        damage: Double,
        modifiers: ProjectileDamageModifiers = ProjectileDamageModifiers(),
        killerPlayerId: String? = null,
    ): Double {
        if (!target.alive || target.deathPending || target.health == null || target.exhibitionPedestal) return 0.0
        require(damage.isFinite() && damage >= 0.0) { "Damage must remain finite and nonnegative" }
        val attachment = target.attachment
        val incoming = if (attachment != null) {
            val parent = runtime.currentStepState.units[attachment.parentId]?.takeIf { it.alive && !it.reclaimed } ?: return 0.0
            val remainder = damageAfterShield(parent, damage, modifiers)
            if (target.definition.attachmentModule?.empty == true) return 0.0
            remainder
        } else damage
        val before = checkNotNull(target.health)
        val targetDamage = incoming * if (target.definition.building != null ||
            target.definition.directHitTargetKind == DirectHitTargetKind.NATIVE_BUILDING
        ) modifiers.building else 1.0
        val armor = target.definition.durability?.armor
        val armoredDamage = if (armor != null && armor.reduction > 0.0 && targetDamage > armor.minimumDamage)
            maxOf(armor.minimumDamage, targetDamage - armor.reduction) else targetDamage
        val constructionDamage = if (target.constructionProgress < 1f) armoredDamage * 1.75 else armoredDamage
        require(constructionDamage.isFinite()) { "Construction damage must remain finite" }
        val applied = target.definition.durability?.maxDamagePerHit?.let { minOf(constructionDamage, it) } ?: constructionDamage
        val rawAfter = maxOf(0.0, before - damageAfterShield(target, applied, modifiers))
        val after = if (target.immortalTarget) {
            maxOf(maxOf(1.0, checkNotNull(target.definition.maximumHealth) * 0.35), rawAfter)
        } else {
            rawAfter
        }
        target.health = after
        if (after < before) target.sandboxPreservesPositiveAttachmentHealth = false
        runtime.currentStepState.pendingEvents += Event("unit-damaged", target.unitId)
        if (!target.alive && attachment == null) processDeath(target, killerPlayerId)
        return before - after
    }

    private fun damageAfterShield(target: MutableUnit, applied: Double, modifiers: ProjectileDamageModifiers): Double =
        UnitShield.damage(target, applied, modifiers) { runtime.currentStepState.pendingEvents += Event("shield-damaged", target.unitId) }

    fun processDeath(target: MutableUnit, killerPlayerId: String? = null) {
        val stepState = runtime.currentStepState
        stepState.movePlanning.cancel(target.unitId)
        stepState.pendingFlowStart.remove(target.unitId)
        target.spiderBlink = null
        val blinkLedger = CustomUnitActions.dropBlinkOnDeath(target, runtime.currentStepState.productionLedger)
        if (blinkLedger !== runtime.currentStepState.productionLedger) runtime.currentStepState.pendingEvents += Event("unit-action-refunded", target.unitId)
        runtime.currentStepState.productionLedger = blinkLedger
        if (target.definition.nuclearSilo != null) {
            if (target.ordnance.queue.isNotEmpty()) runtime.currentStepState.pendingEvents += Event("unit-action-refunded", target.unitId)
            runtime.currentStepState.productionLedger = NuclearOrdnance.discard(target, checkNotNull(runtime.currentStepState.productionLedger))
        }
        val cargoIds = target.transportState?.passengerIds
        Transport.onDeath(target, runtime.currentStepState.units, checkNotNull(runtime.currentScenario).map, deferCargo = NautilusMotion.slowDeath(target))
        runtime.currentStepState.spatialIndex.remove(target.unitId)
        for (cid in target.attachmentIds.values) runtime.currentStepState.spatialIndex.remove(cid)
        if (cargoIds != null) {
            for (cid in cargoIds) runtime.currentStepState.units[cid]?.let(runtime.currentStepState.spatialIndex::relocate)
        }
        runtime.currentStepState.missileTargets = runtime.currentStepState.missileTargets?.remove(target.unitId)
        val activeLedger = runtime.currentStepState.productionLedger
        if (activeLedger != null && activeLedger.isActive(target.unitId)) {
            if (activeLedger.upgradeQueue(target.unitId).isNotEmpty())
                runtime.currentStepState.pendingEvents += Event("upgrade-refunded", target.unitId)
            if (activeLedger.queue(target.unitId).isNotEmpty())
                runtime.currentStepState.pendingEvents += Event("production-refunded", target.unitId)
            if (activeLedger.actionQueue(target.unitId).any { it.cost > 0 })
                runtime.currentStepState.pendingEvents += Event("unit-action-refunded", target.unitId)
            runtime.currentStepState.productionLedger = activeLedger.destroyFactory(target.unitId)
        }
        target.attackCommand = null
        target.bomberApproach = null
        target.taskQueue = UnitTaskQueue()
        target.cancelRoute(clearRequested = true)
        if (!NautilusMotion.slowDeath(target) &&
            (target.definition.afterburn == null || target.definition.movement.type != MovementType.AIR)
        ) {
            target.speed = 0.0
            target.flightVelocity = Position(0.0, 0.0)
        }
        if (target.definition.movement.type == MovementType.AIR && target.amphibiousState == null &&
            target.definition.transport != TransportProfile.NATIVE_DROPSHIP &&
            target.definition.movement.flight?.slowDeathFall != true &&
            target.definition.afterburn == null
        ) target.height = 0.0
        target.angularVelocity = 0.0
        target.clearWeaponTargets()
        runtime.onUnitDestroyed(target, killerPlayerId)
        emitWorldSound(target.definition.deathSound, target.position)
        runtime.currentStepState.pendingEvents += Event("unit-died", target.unitId)
        target.definition.deathExplosion?.takeIf {
            target.constructionProgress >= 1f && (!it.nuclear || checkNotNull(runtime.currentScenario).nukesEnabled)
        }?.let { profile ->
            val id = runtime.allocateObjectId()
            val explosion = MutableProjectile(
                id,
                target.unitId,
                null,
                target.position,
                0.0,
                maxOf(99.0, profile.expandTime.toDouble()),
                Position(0.0, 0.0),
                0f,
                0.0,
                0.0,
                instant = true,
                nonDeflectable = true,
                expansion = AreaExpansion(profile, profile.expandTime),
                appearance = if (profile.nuclear) ProjectileAppearance.NUCLEAR else ProjectileAppearance.STANDARD,
                alwaysVisibleInFog = profile.nuclear,
                revealFogPending = profile.nuclear,
            )
            registerProjectile(explosion)
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("born", projectileObservation(explosion))
        }
    }

    fun projectileObservation(projectile: MutableProjectile): ProjectileObservation = ProjectileObservation(
        projectile.objectId,
        projectile.sourceUnitId,
        projectile.targetUnitId,
        projectile.position,
        projectile.heading,
        projectile.remainingLife,
        projectile.offset,
        projectile.scatter,
        projectile.height,
        projectile.age,
        projectile.deflectionHealth,
        projectile.intercepted,
        projectile.ground?.let {
            GroundProjectileObservation(
                Position(it.x.toDouble(), it.y.toDouble()),
                it.height,
                projectile.verticalSpeed,
                projectile.groundDistanceSquared,
            )
        } ?: projectile.interception?.let {
            GroundProjectileObservation(it.launchTarget, 0f, projectile.speed.toFloat())
        } ?: projectile.nuclearTarget?.let {
            GroundProjectileObservation(it, 0f, projectile.speed.toFloat())
        } ?: projectile.scoutPayload?.let {
            GroundProjectileObservation(it.target, 0f, projectile.speed.toFloat())
        },
        projectile.missile?.let {
            MissileObservation(projectile.speed.toFloat(), projectile.missileReachedApex, projectile.missileRawAz)
        },
        projectile.expansion?.let { AreaExpansionObservation(it.remaining, it.radius, it.hitUnitIds) },
        projectile.sourceWeaponName,
        projectile.ballistic?.let {
            BallisticObservation(projectile.speed.toFloat(), projectile.ballisticReachedApex, projectile.ballisticRawAz)
        },
        projectile.appearance,
        projectile.lightningSegment,
        projectile.beamSegment?.copy(textureOffset = projectile.age * 2f),
        projectile.alwaysVisibleInFog,
    )
}

package com.rustedwarfare.reforge.core.sim.combat
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.content.GroundProjectileProfile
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
import com.rustedwarfare.reforge.core.sim.units.Transport

/**
 * Combat weapons, target acquisition, firing, point defense, and interception launch.
 * Projectile stepping, retargeting, area/splash damage, and death settlement live in
 * [CombatProjectileSettlement]. Depends strictly on [StepRuntimeAccess].
 */
internal class CombatSimulation(private val runtime: StepRuntimeAccess) {
    private var cachedTeamsPlayers: List<Player>? = null
    private var cachedTeamsByPlayer: Map<String, String?> = emptyMap()
    private var stepOwnerBounds: OwnerBounds? = null
    private var stepInitialUnitCount: Int = -1
    private val stepOwnerBoundsScratch = OwnerBounds()
    private val namedWeaponCandidateScratch = ArrayList<MutableUnit>(32)
    private val beamOffsetsScratch = OrderedIdTable<Position>()
    private var reusableNamedWeaponFrame: NamedWeaponFrame? = null
    private var activeNamedWeaponActor: MutableUnit? = null
    private val preboundNamedWeaponFire: (MutableUnit, MutableCombat, CombatProfile, Double, NamedWeaponDefinition, Int) -> Unit =
        { target, state, weapon, delay, definition, slotIndex ->
            fireWeapon(checkNotNull(activeNamedWeaponActor), target, state, weapon, delay, definition, slotIndex)
        }
    private val settlement = CombatProjectileSettlement(runtime, this)

    internal val targetOrder = TargetOrder()

    internal fun untrackInFlightNuke(projectile: MutableProjectile) {
        if (projectile.countedAsInFlightNuke) {
            projectile.countedAsInFlightNuke = false
            runtime.currentStepState.inFlightNuclearCount--
        }
    }

    internal fun beginStepOwnerBounds(units: Collection<MutableUnit>): Boolean {
        stepOwnerBounds = stepOwnerBoundsScratch
        stepInitialUnitCount = units.size
        return stepOwnerBoundsScratch.begin(runtime.currentStepState.slots, checkNotNull(runtime.currentScenario).players)
    }

    internal fun expandStepOwnerBounds(ownerPlayerId: String, position: Position) {
        stepOwnerBounds?.expand(ownerPlayerId, position)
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
        includePassive: Boolean = false,
    ): Boolean {
        val ownerBoxes = stepOwnerBounds ?: return true
        if (runtime.currentStepState.units.size != stepInitialUnitCount) return true
        return ownerBoxes.hostile(actorOwnerId, actorTeamId, center, rangeWithMargin, players, includePassive = includePassive)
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

    private val creations = ArrayDeque<MutableProjectile>()
    private var creating = false

    internal fun registerProjectile(projectile: MutableProjectile) {
        projectile.alive = true
        val step = runtime.currentStepState
        projectile.worldId = step.activeSubWorldId
        step.projectiles.add(projectile)
        if (projectile.damageModifiers.effects != null) {
            // A chain of child projectiles must not consume one stack frame per generation.
            creations.addLast(projectile)
            if (!creating) {
                creating = true
                try {
                    while (creations.isNotEmpty()) settlement.onCreate(creations.removeFirst())
                } finally {
                    creations.clear()
                    creating = false
                }
            }
        }
        if (projectile.nuclearTarget != null && ProjectileInterception.isInFlight(projectile)) {
            if (!projectile.countedAsInFlightNuke) {
                projectile.countedAsInFlightNuke = true
                step.inFlightNuclearCount++
            }
        }
        if (projectile.beam) {
            val map = step.activeBeamsBySource.getOrPut(projectile.sourceUnitId) { step.slots.borrowBeamTable() }
            map[projectile.sourceWeaponName ?: ""] = projectile
            step.slots.setBeams(step.units[projectile.sourceUnitId], map)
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
                if (map.isEmpty()) {
                    step.activeBeamsBySource.remove(projectile.sourceUnitId)
                    step.slots.setBeams(step.units[projectile.sourceUnitId], null)
                    step.slots.recycleBeamTable(map)
                }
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
        if (unit.primaryCombatTargetId == null) return null
        val input = checkNotNull(runtime.currentScenario)
        val target = runtime.currentStepState.primaryTarget(unit)?.takeIf {
            CombatTargetQuery.isEnemy(unit, it, input.players) &&
                CombatTargetQuery.canAttackAirCategory(unit, it, input.map, runtime.currentStepState.slots) &&
                runtime.isVisibleTo(unit.ownerPlayerId, it.position, it.nativeTransportPlacement)
        }
        val range = maxOf(UnitCombat.range(unit).toFloat() + 110f, 190f)
        if (target != null && UnitCombat.range(unit) > 0.0 && CombatTargetQuery.patrolDistanceSquared(unit, target) < range * range) return target
        unit.primaryCombatTargetId = null
        unit.cancelRoute()
        unit.lastAttackPathAttemptStep = null
        return null
    }

    fun acquirePatrolTarget(unit: MutableUnit): MutableUnit? {
        val input = checkNotNull(runtime.currentScenario)
        if (UnitCombat.range(unit) <= 0.0) return null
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
            vision = vision, slots = runtime.currentStepState.slots,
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
        val instanceLimit = runtime.currentStepState.slots.overlay(unit)?.stats?.maxHp
        val maximum = instanceLimit ?: unit.definition.maximumHealth
        val rate = unit.effectiveStats?.extra?.get("selfregenrate")?.toFloat() ?: unit.definition.selfRegenRate
        val regeneration = if (unit.immortalTarget && maximum != null) {
            maxOf(rate, (maximum * 0.02).toFloat())
        } else {
            rate
        }
        if (regeneration == 0f || maximum == null || !unit.alive) return
        if (regeneration < 0f) {
            if (runtime.currentStepState.slots.overlay(unit)?.invulnerable == true) return
            val before = checkNotNull(unit.health)
            val health = before + regeneration * delta
            val floor = if (unit.effectiveStats?.traits?.invulnerable == true) minOf(1.0, checkNotNull(unit.health))
                else if (unit.definition.rules?.immortal == true) Double.MIN_VALUE else 0.0
            unit.health = maxOf(floor,health)
            runtime.currentStepState.scriptEdges?.health(runtime.currentStepState, unit, before)
            if (!unit.alive) processDeath(unit)
            return
        }
        val checkedMax = checkNotNull(maximum)
        val health = checkNotNull(unit.health)
        if (health >= checkedMax) return
        val restored = health.toFloat() + regeneration * delta
        require(restored.isFinite()) { "HP regeneration must remain finite" }
        unit.health = if (instanceLimit != null) minOf(instanceLimit, restored.toDouble())
            else minOf(checkedMax.toFloat(), restored).toDouble()
        runtime.currentStepState.scriptEdges?.health(runtime.currentStepState, unit, health)
    }

    fun updateWeapon(
        unit: MutableUnit,
        delta: Double,
        preferredTarget: MutableUnit? = runtime.currentStepState.tacticalTarget(unit),
        hasAnyHostileOnMap: Boolean = true,
    ) {
        if (unit.effectiveStats?.traits?.holdFire == true && unit.attackCommand == null) {
            unit.clearWeaponTargets()
            return
        }
        if (unit.immortalTarget || unit.exhibitionPedestal || unit.pacifistShowcase) return
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(unit.ownerPlayerId)) return
        val attachmentParent = unit.attachment?.let { runtime.currentStepState.units[it.parentId] }
        if (attachmentParent != null && (attachmentParent.immortalTarget || attachmentParent.exhibitionPedestal || attachmentParent.pacifistShowcase)) {
            return
        }
        val policy = unit.attachment?.slot?.policy
        if (unit.definition.combat != null && UnitCombat.range(unit) <= 0.0 ||
            policy?.canAttack == false || policy?.only == true && preferredTarget == null) {
            unit.clearWeaponTargets()
            return
        }
        val mounts = unit.definition.combat?.namedWeapons?.ordered
        if (mounts != null && mounts.first().firing?.passive == false && unit.attackCommand == null &&
            preferredTarget == null && mounts.none { it.canShoot && it.firing?.passive != false }) return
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
            if (!ownerBoxes.hostile(unit, runtime.currentStepState.slots, range)) return
        }
        val vision = runtime.visionFor(unit.ownerPlayerId)
        fun eligible(target: MutableUnit) =
            CombatTargetQuery.canEngageTarget(unit, target, input.players, input.map, vision, runtime.currentStepState.slots)
        fun inRange(target: MutableUnit) = ScreenPlane.distanceSquared(unit.position, target.position) <
            weapon.attackRange * weapon.attackRange
        val manual = unit.attackCommand
        val manualTarget = manual?.let { runtime.currentStepState.units[it.targetUnitId]?.takeIf { candidate -> eligible(candidate) && inRange(candidate) } }
        val patrol = unit.tasks.firstOrNull()?.kind == UnitTaskKind.PATROL
        val target = if (unit.effectiveStats?.traits?.holdFire == true) manualTarget else if (policy?.only == true) {
            preferredTarget?.takeIf { eligible(it) && inRange(it) }
        } else if (patrol) {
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
                ?: runtime.currentStepState.primaryTarget(unit)?.takeIf { eligible(it) && inRange(it) }
                ?: CombatTargetQuery.nearestEnemyInSpatialIndex(unit, runtime.currentStepState.spatialIndex, input.players, input.map, vision, runtime.currentStepState.slots)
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
        if (weapon.projectile.damageModifiers.effects?.flight?.course?.changeAim == true)
            runtime.currentStepState.slots.beamsOf(unit)?.get("")?.takeIf { it.alive && it.targetUnitId == target.unitId }
                ?.let { state.offset = it.offset }
        if (singleNamed?.firing?.passive == false && manualTarget !== target && preferredTarget !== target) return
        val residual = if (singleNamed?.firing?.fixed == true) OrdinaryWeapon.fixedAim(unit, target, delta, state)
            else OrdinaryWeapon.aim(unit, target, delta)
        if (state.cooldown > 0.0 || kotlin.math.abs(residual) >= 5.0 || !WeaponEnergy.canFire(unit, weapon.energyUsage)) return
        fireWeapon(unit, target, state, weapon)
    }

    // The first independent turret that cannot use the primary pays for one stable scan.
    // All target selection precedes aiming and firing, so positions and visibility are unchanged.
    private val scanAlternatives: () -> List<MutableUnit> = {
        val unit = checkNotNull(activeNamedWeaponActor)
        val input = checkNotNull(runtime.currentScenario)
        val vision = runtime.visionFor(unit.ownerPlayerId)
        val globalRange = UnitCombat.range(unit)
        val scratch = namedWeaponCandidateScratch
        val actorOwner = unit.ownerPlayerId
        val actorTeam = CombatTargetQuery.teamId(unit, input.players)
        val maxBoxRange = globalRange + 1e-6
        val maxRangeSq = maxBoxRange * maxBoxRange
        runtime.currentStepState.spatialIndex.forEachInAllLayersCenterBoxUnordered(unit.position, maxBoxRange) { candidate ->
            if (!candidate.alive || candidate.carriedBy != null || candidate.health == null) return@forEachInAllLayersCenterBoxUnordered
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(candidate.ownerPlayerId)) return@forEachInAllLayersCenterBoxUnordered
            if (!CombatTargetQuery.tagsAllow(unit, candidate, runtime.currentStepState.slots)) return@forEachInAllLayersCenterBoxUnordered
            if (!CombatTargetQuery.isEnemy(actorOwner, candidate, input.players)) return@forEachInAllLayersCenterBoxUnordered
            if (ScreenPlane.distanceSquared(unit.position, candidate.position) > maxRangeSq) return@forEachInAllLayersCenterBoxUnordered
            if (!CombatTargetQuery.isVisibleInVision(candidate, input.map, vision)) return@forEachInAllLayersCenterBoxUnordered
            scratch.add(candidate)
        }
        if (scratch.size > 1) {
            targetOrder.sort(scratch)
        }
        scratch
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
                    runtime.currentStepState.units.size == stepInitialUnitCount &&
                        !ownerBoxes.hostile(unit, runtime.currentStepState.slots, globalRange + 64.0)
                )
            )
        val vision = runtime.visionFor(unit.ownerPlayerId)
        val scratch = namedWeaponCandidateScratch
        scratch.clear()
        try {
            fun globalEligible(target: MutableUnit) =
                CombatTargetQuery.canEngageTarget(unit, target, input.players, input.map, vision, runtime.currentStepState.slots) &&
                    ScreenPlane.distanceSquared(unit.position, target.position) < globalRange * globalRange
            val hold = unit.effectiveStats?.traits?.holdFire == true
            val exclusive = unit.attachment?.slot?.policy?.only == true || hold
            val manual = if (hold) unit.attackCommand?.let {
                runtime.currentStepState.units[it.targetUnitId]?.takeIf(::globalEligible)
            } else if (exclusive) preferredTarget?.takeIf(::globalEligible)
            else unit.attackCommand?.let { runtime.currentStepState.units[it.targetUnitId]?.takeIf(::globalEligible) }
                ?: preferredTarget?.takeIf(::globalEligible)
            val primary = if (exclusive) {
                unit.sharedWeaponTargetId = manual?.unitId
                manual
            } else if (patrol) {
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
                (manual ?: runtime.currentStepState.primaryTarget(unit)?.takeIf(::globalEligible)
                    ?: if (skipSpatialScan) null else CombatTargetQuery.nearestEnemyInSpatialIndex(
                        unit, runtime.currentStepState.spatialIndex, input.players, input.map, vision, runtime.currentStepState.slots,
                    )).also {
                    unit.sharedWeaponTargetId = it?.unitId
                }
            }
            val allowFallback = !exclusive && !skipSpatialScan && (!patrol || unit.primaryCombatTargetId != null) &&
                unit.definition.combat?.let { it.multiTargeting && (it.namedWeapons?.ordered?.size ?: 0) > 1 } == true
            val unitBeams = runtime.currentStepState.slots.beamsOf(unit)
            val beamOffsets: Map<String, Position> = if (unitBeams.isNullOrEmpty()) {
                emptyMap()
            } else {
                beamOffsetsScratch.clear()
                for (i in 0 until unitBeams.size) {
                    val name = unitBeams.id(i)
                    val beam = unitBeams.item(i)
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
                candidates = scratch,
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
                scratch,
                primary,
                manual,
                input.map,
                beamOffsets,
            ).also { reusableNamedWeaponFrame = it }
            frame.pendingScan = if (allowFallback) scanAlternatives else null
            frame.slots = runtime.currentStepState.slots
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
        unit: MutableUnit, target: MutableUnit, state: MutableCombat, weapon: CombatProfile,
        effectiveDelay: Double = weapon.shootDelay, definition: NamedWeaponDefinition? = null, slotIndex: Int = -1,
    ) {
        val mount = definition ?: weapon.namedWeapons?.ordered?.singleOrNull()
        val rules = mount?.firing
        if (rules == null) {
            releaseProjectile(unit, target, state, weapon, effectiveDelay, definition, slotIndex)
            return
        }
        val step = runtime.currentStepState
        val input = checkNotNull(runtime.currentScenario)
        if (!CombatTargetQuery.allowed(mount, target, step.slots)) return
        if (rules.melee) {
            val reach = maxOf(rules.reach, unit.definition.radius + target.definition.radius + 2.0)
            if (ScreenPlane.distanceSquared(unit.position, target.position) > reach * reach) return
        }
        val category = when {
            CombatTargetQuery.isFlying(target) -> rules.air
            CombatTargetQuery.isUnderwater(target) -> rules.submerged
            else -> rules.land
        }
        val evaluator = if (category == null && rules.gate == null && rules.condition == null) null else {
            val bus = step.modBus ?: ModEventActionBus().also { step.modBus = it }
            LogicBooleanEvaluator(step,input,unit,target,bus)
        }
        if (category != null && evaluator?.evaluate(category) != true ||
            rules.gate != null && evaluator?.evaluate(rules.gate) != true) return
        if (!runtime.payForShot(unit,mount)) return
        val selected = if (rules.condition?.let { evaluator?.evaluate(it) } == true)
            weapon.copy(projectile = unit.definition.projectileTable.getValue(checkNotNull(rules.alternate))) else weapon
        val spread = if (rules.spread == 0.0) Position(0.0, 0.0) else {
            val n = OrdinaryWeapon.sample(checkNotNull(input.combatContract).worldSeed, step.combatFrame,
                checkNotNull(unit.objectId), unit, 11, -10000, 10001, state)
            val angle = ScreenPlane.desired(unit.position, target.position) + n * .0001 * rules.spread
            val shift = ScreenPlane.displacement(angle, StrictMath.sqrt(ScreenPlane.distanceSquared(unit.position, target.position)))
            Position(unit.position.x + shift.x - target.position.x, unit.position.y + shift.y - target.position.y)
        }
        state.offset = spread
        releaseProjectile(unit, target, state, selected, effectiveDelay, definition, slotIndex)
        if (rules.stop) {
            unit.attackCommand = null
            unit.clearWeaponTargets()
        } else if (rules.clear) state.targetId = null
        if (rules.freeze > 0 && unit.effectiveStats?.traits?.stunImmune != true) {
            val overlay = step.slots.edit(unit)
            val end = runtime.currentRecordingStepIndex + StrictMath.ceil(rules.freeze).toLong()
            val until = maxOf(overlay.patches["weapon:hold"]?.untilStep ?: 0, end)
            overlay.patch("weapon:hold", StatPatch(untilStep = until))
            unit.speed = 0.0
        }
        if (rules.unload > 0) Transport.launch(step, unit, target, step.buildingTerrain?.collisionMap ?: input.map, rules.unload)
        if (rules.actions.isNotEmpty()) runtime.shootActions(unit, target, rules.actions)
        if (rules.suicide && unit.alive) {
            unit.health = 0.0
            processDeath(unit)
        }
    }

    private fun releaseProjectile(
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
        val stats = runtime.currentStepState.slots.overlay(unit)?.stats
        val factor = runtime.currentStepState.slots.damageFactor(unit)
        state.cooldown = effectiveDelay * (stats?.fireRate ?: 1.0)
        definition?.let { NamedWeaponRuntime.fired(unit, it, slotIndex) }
        val bomber = !unit.definition.nativeIni && unit.definition.attackMovement == AttackMovementProfile.BOMBER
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
                weapon.projectile.directDamage * factor,
                deflectionHealth = weapon.projectile.deflectionHealth,
                nonDeflectable = weapon.projectile.nonDeflectable,
                missile = missile,
                damageModifiers = weapon.projectile.damageModifiers,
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
        val lift = unit.launchHeight(definition)
        val reuse = weapon.projectile.instantReuseLast
        val isBeamShot = weapon.projectile.beam != null ||
            (weapon.projectile.instant && weapon.projectile.ground == null && (weapon.projectile.laserEffect || reuse))
        if (isBeamShot) {
            val beamKey = definition?.name ?: ""
            var previous = runtime.currentStepState.slots.beamsOf(unit)?.get(beamKey)?.takeIf { it.alive }
            if (previous != null && (weapon.projectile.beam == null && !reuse ||
                    reuse && previous.targetUnitId != target.unitId ||
                    previous.damageModifiers.effects !== weapon.projectile.damageModifiers.effects)) {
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
                weapon.projectile.directDamage * factor,
                lift,
                splash = weapon.projectile.splash?.scaled(factor),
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
            beam.height = lift
            if (previous != null) {
                beam.damage = weapon.projectile.directDamage * factor
                beam.splash = weapon.projectile.splash?.scaled(factor)
                if (beam.damageModifiers.effects?.flight?.course?.keepHits != true) beam.areaHits = emptySet()
            }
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
            val point = GroundWeapon.snapshot(unit, target, muzzle, contract.worldSeed, runtime.currentStepState.combatFrame, actorId, randomState, weapon)
            if ((definition ?: weapon.namedWeapons?.ordered?.singleOrNull())?.firing == null) point
            else point.copy(x = point.x + capturedOffset.x.toFloat(), y = point.y + capturedOffset.y.toFloat())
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
            if (ground == null || weapon.projectile.damageModifiers.effects != null) target.unitId else null,
            position,
            state.turretHeading,
            weapon.projectile.life,
            capturedOffset,
            scatter,
            speed,
            weapon.projectile.directDamage * factor,
            if (ground == null) lift else lift.toFloat().toDouble(),
            deflectionHealth = weapon.projectile.deflectionHealth,
            instant = weapon.projectile.instant,
            nonDeflectable = weapon.projectile.nonDeflectable,
            ground = if (ground == null || factor == 1.0) ground else ground.copy(profile = ground.profile.scaled(factor)),
            verticalSpeed = ground?.profile?.initialVerticalSpeed ?: 0f,
            sourceWeaponName = definition?.name,
            acceleration = weapon.projectile.acceleration,
            splash = weapon.projectile.splash?.scaled(factor),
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

    fun fireAtPoint(unit: MutableUnit, turret: String, override: String?, point: Position) {
        val base = unit.definition.combat ?: return
        val assembly = base.weaponAssembly
        val slot = assembly.byName[turret]
        val weapon = slot?.profile ?: base
        val projectile = override?.let(unit.definition.projectileTable::getValue) ?: weapon.projectile
        val state = runtime.currentStepState
        val muzzle = if (slot != null && unit.namedWeaponSlots != null)
            NamedWeaponRuntime.muzzleSlot(unit, assembly, slot, unit.requireNamedWeaponSlot(turret)) else unit.position
        val factor = state.slots.damageFactor(unit)
        val shape = projectile.ground ?: GroundProjectileProfile(projectile.splash?.damage ?: projectile.directDamage.toFloat(),
            projectile.splash?.radius ?: 1f, 0f, 0f, 0f, resolveAtSnapshot = true)
        val seed = runtime.currentScenario?.combatContract?.worldSeed ?: 0
        fun scatter() = if (shape.spread == 0f) 0.0 else (checkNotNull(state.modBus).sample(seed) * 2.0 - 1.0) * shape.spread
        val snapshot = GroundShot((point.x + scatter()).toFloat(), (point.y + scatter()).toFloat(),
            projectile.damageModifiers.effects?.flight?.course?.elevation(0.0) ?: 0f,
            shape.copy(areaDamage = (shape.areaDamage * factor).toFloat()))
        val shot = MutableProjectile(runtime.allocateObjectId(), unit.unitId, null, muzzle,
            ScreenPlane.normalize(ScreenPlane.desired(muzzle, point)), projectile.life, Position(0.0, 0.0), 0f,
            projectile.speed, projectile.directDamage * factor, unit.launchHeight(slot?.definition),
            deflectionHealth = projectile.deflectionHealth, instant = projectile.instant,
            nonDeflectable = projectile.nonDeflectable, ground = snapshot, verticalSpeed = shape.initialVerticalSpeed,
            sourceWeaponName = slot?.definition?.name, acceleration = projectile.acceleration,
            damageModifiers = projectile.damageModifiers, sourceOwnerId = unit.ownerPlayerId, endOfLife = projectile.endOfLife,
            appearance = ProjectileAppearance.fromDescriptor(projectile.appearance, ProjectileAppearance.STANDARD),
            hitSound = projectile.hitSound)
        registerProjectile(shot)
        state.pendingProjectileEvents += ProjectileEventObservation("born", projectileObservation(shot))
        state.pendingEvents += Event("projectile-fired", unit.unitId)
        emitWorldSound(weapon.fireSound, muzzle)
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
        val step = runtime.currentStepState
        PointDefense.advance(unit, delta, step.projectiles, step.units, teams, index, runtime) { mount, muzzle, shot ->
            emitWorldSound(mount.fireSound, muzzle)
            step.pendingProjectileEvents += ProjectileEventObservation(
                "deflected", projectileObservation(shot), interceptorUnitId = unit.unitId,
            )
        }
    }

    fun updateProjectileInterception(unit: MutableUnit, input: Scenario) {
        if (unit.definition.nativeIni && TaggedInterception.advance(runtime,this,unit,input)) return
        val inFlightNukes = runtime.currentStepState.inFlightNuclearCount
        if (inFlightNukes <= 0 && (unit.definition.nuclearSilo == null && unit.definition.attachmentModule == null &&
            unit.ordnance.ammo == 0 || runtime.currentStepState.projectiles.none { it.nukeTagged && it.alive })) return
        val target = ProjectileInterception.target(unit, runtime.currentStepState.projectiles, runtime.currentStepState.units, input.players, if (inFlightNukes == 0) -1 else inFlightNukes) ?: return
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

    internal fun applyPrimitiveDamage(target: MutableUnit, amount: Double, sourceOwnerId: String? = null, piercing: Double = 0.0, sourceId: String? = null): Double =
        settlement.applyPrimitiveDamage(target, amount, sourceOwnerId, piercing, sourceId)

    fun projectileObservation(projectile: MutableProjectile): ProjectileObservation =
        settlement.projectileObservation(projectile)
}

internal fun MutableUnit.launchHeight(mount: NamedWeaponDefinition?): Double {
    val firing = (mount ?: definition.combat?.namedWeapons?.ordered?.singleOrNull())?.firing ?: return height
    return height + firing.height + firing.barrelHeight
}

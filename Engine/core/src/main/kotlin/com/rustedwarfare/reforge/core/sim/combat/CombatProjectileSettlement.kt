package com.rustedwarfare.reforge.core.sim.combat
import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.content.DeathExplosionProfile
import com.rustedwarfare.reforge.core.content.DirectHitTargetKind
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.ProjectileDamageModifiers
import com.rustedwarfare.reforge.core.content.ScoutPayloadStage
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Projectile stepping, interception, missile retargeting, area/splash damage, death settlement,
 * and projectile observation projection extracted from [CombatSimulation].
 * Depends strictly on [StepRuntimeAccess] and its owning [CombatSimulation].
 */
internal class CombatProjectileSettlement(
    private val runtime: StepRuntimeAccess,
    private val combat: CombatSimulation,
) {
    private val extended = ProjectileMutatorAndPushSettlement(runtime, combat)

    fun onCreate(shot: MutableProjectile) {
        val effect = shot.damageModifiers.effects ?: return
        val state = runtime.currentStepState
        val flight = effect.flight
        if (flight.nuclear) shot.nukeTagged = true
        if (flight.course.visible) shot.alwaysVisibleInFog = true
        if (flight.follow) shot.damageModifiers = shot.damageModifiers.copy(parentAnchor = state.units[shot.sourceUnitId]?.position)
        if (flight.create.isEmpty()) return
        val table = runtime.currentScenario?.unitDefinitions?.get(effect.ownerType)?.projectileTable ?: return
        var spawned = 0
        for (group in flight.create) repeat(group.count) {
            if (state.projectiles.size >= 4096) return
            if (spawned < group.maxSpawn && extended.split(shot,table.getValue(group.name),shot.position,group)) spawned++
        }
    }

    private var splitBudget = 0
    private val areaTargetScratch = ArrayList<MutableUnit>(32)
    private var areaTargetScratchInUse: Boolean = false
    private val retargetCandidateScratch = ArrayList<MutableUnit>(16)
    private val trackedProjectileTargetsScratch = LongObjectTable<MutableProjectile>(64)

    fun resetCaches() {
        areaTargetScratch.clear()
        areaTargetScratchInUse = false
        retargetCandidateScratch.clear()
        trackedProjectileTargetsScratch.clear()
    }

    fun updateProjectiles(delta: Double, stepStartNextObjectId: Long) {
        splitBudget = 4096
        val stepState = runtime.currentStepState
        val tempVision = stepState.temporaryVision
        if (tempVision.isNotEmpty() && delta != 0.0) {
            val dFloat = delta.toFloat()
            var anyExpired = false
            for (i in 0 until tempVision.size) {
                if (tempVision[i].remaining - dFloat < 0f) {
                    anyExpired = true
                    break
                }
            }
            if (!anyExpired) {
                for (i in 0 until tempVision.size) {
                    val tv = tempVision[i]
                    stepState.recordTemporaryVisionRollback(tv, tv.remaining)
                    tv.remaining = tv.remaining - dFloat
                }
            } else {
                val updated = ArrayList<TemporaryVision>(tempVision.size)
                for (i in 0 until tempVision.size) {
                    val tv = tempVision[i]
                    val rem = tv.remaining - dFloat
                    if (rem >= 0f) updated.add(tv.copy(remaining = rem))
                }
                stepState.temporaryVision = if (updated.isEmpty()) emptyList() else updated
            }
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
        val trackedTargets: LongObjectTable<MutableProjectile>? = if (hasInterceptor) {
            trackedProjectileTargetsScratch.clear()
            for (i in 0 until projectiles.size) {
                val p = projectiles[i]
                trackedProjectileTargetsScratch[p.objectId] = p
            }
            trackedProjectileTargetsScratch
        } else null
        try {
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
            combat.compactProjectiles()
        } finally {
            if (trackedTargets != null) trackedTargets.clear()
        }
    }

    private fun updateScoutPayload(shot: MutableProjectile, payload: ScoutPayload, delta: Double) {
        if (shot.intercepted) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("intercepted", projectileObservation(shot))
            combat.retireProjectile(shot)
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
            runtime.currentStepState.units[shot.sourceUnitId]?.takeIf { it.namedWeaponSlots != null }?.let { source ->
                val weapon = checkNotNull(shot.sourceWeaponName)
                when (payload.stage) {
                    ScoutPayloadStage.MOTHER -> for (offset in listOf(15.0, -180.0)) {
                        combat.addScoutPayload(source, weapon, shot.position, shot.height, shot.heading + offset, payload.target, ScoutPayloadStage.SPLIT, payload.payloadUnitTypeId)
                    }
                    ScoutPayloadStage.SPLIT ->
                        combat.addScoutPayload(source, weapon, shot.position, shot.height, shot.heading, payload.target, ScoutPayloadStage.FAST_TURN, payload.payloadUnitTypeId)
                    ScoutPayloadStage.FAST_TURN -> Unit
                }
            }
        }
        if (hit || expired) combat.retireProjectile(shot)
    }

    private fun updateSingleProjectile(projectile: MutableProjectile, elapsed: Double, trackedTargets: LongObjectTable<MutableProjectile>?) {
        if (!projectile.alive) return
        val delta = extended.travelTime(projectile, elapsed)
        if (delta <= 0.0) return
        val scout = projectile.scoutPayload
        if (scout != null) {
            updateScoutPayload(projectile, scout, delta)
            return
        }
        val course = projectile.interception
        if (course != null) {
            updateInterceptor(projectile, course, trackedTargets?.get(course.targetId), delta)
            return
        }
        val flight = projectile.damageModifiers.effects?.flight
        if (flight != null) {
            if (flight.follow) extended.follow(projectile)
            if (flight.search || projectile.retargetOnDeath) extended.search(projectile, flight, delta)
        }
        if (projectile.beam) {
            val sourceUnit = runtime.currentStepState.units[projectile.sourceUnitId]?.takeIf { it.alive && !it.reclaimed && it.carriedBy == null }
            val targetUnit = runtime.currentStepState.projectileTarget(projectile)
            if (projectile.instantReuseLast && (sourceUnit == null || targetUnit == null || !targetUnit.alive || targetUnit.reclaimed || targetUnit.carriedBy != null)) {
                projectile.age += delta.toFloat()
                runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("target-ended", projectileObservation(projectile))
                combat.retireProjectile(projectile)
                return
            }
            sourceUnit?.let { source ->
                // A firing action may already have replaced the hull. Keep the saved muzzle
                // while its mount is absent, including during a temporary conversion.
                val profile = source.definition.combat ?: return@let
                val name = projectile.sourceWeaponName
                val assembly = profile.weaponAssembly
                val slot = name?.let { assembly.byName[it] }
                projectile.position = if (name != null) {
                    if (slot == null) return@let
                    val gun = source.namedWeaponSlots?.getOrNull(slot.index) ?: return@let
                    NamedWeaponRuntime.muzzleSlot(source, assembly, slot, gun)
                } else {
                    OrdinaryWeapon.muzzle(source, source.combat ?: return@let, profile)
                }
                projectile.height = source.launchHeight(slot?.definition)
            }
            targetUnit?.let { target ->
                val radius = target.definition.radius.toFloat() * (flight?.sweepRadius ?: .4f) + (flight?.sweepOffset ?: 0f)
                val phase = projectile.age * (flight?.sweepSpeed ?: 1f)
                val x = GroundMath.sin((360f * projectile.scatter + phase) % 360f) * radius
                val y = GroundMath.sin((360f * projectile.scatter + phase * 1.5f) % 360f) * radius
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
                combat.retireProjectile(projectile)
            }
            return
        }
        if (projectile.expansion != null) {
            updateDeathExplosion(projectile, delta)
            return
        }
        if (projectile.missile != null && runtime.currentStepState.projectileTarget(projectile)?.alive == false) retargetMissile(projectile)
        if (flight == null && projectile.retargetOnDeath && runtime.currentStepState.projectileTarget(projectile)?.alive == false) retargetOrdinaryMissile(projectile)
        val target = runtime.currentStepState.projectileTarget(projectile)
        val nuclearTarget = projectile.nuclearTarget
        if (target == null && projectile.ground == null && nuclearTarget == null) {
            projectile.age += delta.toFloat()
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("target-ended", projectileObservation(projectile))
            combat.retireProjectile(projectile)
            return
        }
        if (nuclearTarget != null && projectile.age == 0f) {
            combat.emitWorldSound("reforge:events/nuke-launch", projectile.position, .27f, .8f)
        }
        val hit = if (nuclearTarget != null) BallisticFlight.move(projectile, nuclearTarget, 0f, delta)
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
            if (nuclearTarget != null) {
                projectile.position = nuclearTarget
                projectile.height = 0.0
                projectile.expansion = AreaExpansion(DeathExplosionProfile(5400f, 250f, 75f, nuclear = true), 75f)
                projectile.hitApplied = true
                combat.untrackInFlightNuke(projectile)
                runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("impact", projectileObservation(projectile))
                runtime.currentStepState.pendingSoundTriggers += SoundTriggerObservation("reforge:events/nuke-explode", projectile.position, 1f)
                updateDeathExplosion(projectile, delta)
                return
            }
            val allowed = target == null || extended.permits(projectile, target)
            if (flight != null) impact(projectile, true, target)
            if (flight == null && projectile.ground != null) applyAreaDamage(projectile)
            val killerOwner = projectile.sourceOwnerId ?: runtime.currentStepState.units[projectile.sourceUnitId]?.ownerPlayerId
            val appliedDamage = if (projectile.ground == null && allowed) {
                val amount = extended.modify(projectile, checkNotNull(target), projectile.damage, false, projectile.position)
                applyDamage(target, amount, projectile.damageModifiers, killerOwner, projectile.sourceUnitId)
            } else null
            if (flight != null) resolveSplash(projectile, target)
            else if (projectile.splash != null) applyOrdinarySplash(projectile)
            if (projectile.hitSound != null) {
                combat.emitWorldSound(projectile.hitSound, projectile.position)
            } else if (projectile.appearance == ProjectileAppearance.BOMBER_BOMB) {
                combat.emitWorldSound("reforge:events/bomber-impact", projectile.position, .5f)
            }
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("impact", projectileObservation(projectile), appliedDamage)
            projectile.hitApplied = true
            if (!projectile.lightning && !projectile.beam) {
                combat.retireProjectile(projectile)
                if (projectile.remainingLife == 0.0) spawnExpiryPayload(projectile)
            }
        } else if (projectile.remainingLife == 0.0) {
            expire(projectile)
        } else if (projectile.intercepted) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("intercepted", projectileObservation(projectile))
            combat.retireProjectile(projectile)
        }
    }

    private fun expire(projectile: MutableProjectile) {
        val flight = projectile.damageModifiers.effects?.flight
        val detonate = flight?.detonate == true && !projectile.intercepted
        if (detonate) {
            impact(projectile, true, null, true)
            resolveSplash(projectile, null, expiry = true)
        }
        runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation(
            if (detonate) "impact" else "expired", projectileObservation(projectile))
        combat.retireProjectile(projectile)
        spawnExpiryPayload(projectile)
    }

    private fun spawnExpiryPayload(parent: MutableProjectile) {
        if (parent.damageModifiers.effects != null) impact(parent, false, null)
        val profile = parent.endOfLife ?: return
        if (parent.intercepted || parent.sourceUnitId !in runtime.currentStepState.units) return
        extended.split(parent,profile,parent.position,null)
    }

    private fun resolveSplash(shot: MutableProjectile, target: MutableUnit?, expiry: Boolean = false) {
        val ground = shot.ground
        val shape = ground?.profile
        val damage = shape?.areaDamage ?: shot.splash?.damage ?: return
        val radius = shape?.areaRadius ?: checkNotNull(shot.splash).radius
        val center = when {
            !expiry && shape?.resolveAtSnapshot == true -> Position(ground.x.toDouble(), ground.y.toDouble())
            target != null && shot.instant -> target.position
            else -> shot.position
        }
        val owner = shot.sourceOwnerId ?: runtime.currentStepState.units[shot.sourceUnitId]?.ownerPlayerId
        extended.splash(shot, center, if (shot.instant && target != null) target.height else shot.height, damage, radius) { unit, amount ->
            applyDamage(unit, extended.modify(shot, unit, amount, true, center), shot.damageModifiers, owner, shot.sourceUnitId)
        }
    }

    private fun impact(parent: MutableProjectile, hit: Boolean, target: MutableUnit?, expiry: Boolean = false) {
        val effects = parent.damageModifiers.effects ?: return
        if (parent.intercepted) return
        val state = runtime.currentStepState
        val source = state.units[parent.sourceUnitId] ?: return
        val input = runtime.currentScenario ?: return
        val pos = when {
            expiry -> parent.position
            parent.ground?.profile?.resolveAtSnapshot == true -> checkNotNull(parent.ground).let { Position(it.x.toDouble(), it.y.toDouble()) }
            parent.instant && target != null && parent.ground == null -> target.position
            else -> parent.position
        }
        if (hit && !expiry) extended.deliver(parent, source, target, pos, effects)
        if (hit && effects.reveal && input.players.any { it.playerId == source.ownerPlayerId })
            state.temporaryVision = state.temporaryVision + TemporaryVision(source.ownerPlayerId, pos)
        if (hit && effects.teleport && source.alive && source.attachment == null && source.carriedBy == null &&
            Transport.containsPosition(source, input.map, pos) && PlayableZoneRuntime.isPositionPlayable(pos, input.map)) {
            CustomUnitActions.BlinkEffect.executeTeleport(state, source, pos, input.map)
        }
        if (hit) extended.spawnUnits(source,pos,parent.heading,effects)
        val table = input.unitDefinitions.getValue(effects.ownerType).projectileTable
        var spawned = 0
        for (batch in if (expiry) effects.explode else if (hit) effects.hit + effects.explode else effects.expiry) {
            val profile = table.getValue(batch.name)
            repeat(batch.count) {
                if (splitBudget-- <= 0) return
                if (spawned < batch.maxSpawn && extended.split(parent,profile,pos,batch)) spawned++
            }
        }
    }

    private fun updateInterceptor(shot: MutableProjectile, course: InterceptionCourse, target: MutableProjectile?, delta: Double) {
        val track = target?.let { course.copy(position = it.position, height = it.height.toFloat()) } ?: course
        shot.interception = track
        val hit = if (course.custom) TaggedInterception.advanceRound(shot,track,delta)
            else BallisticFlight.move(shot, track.position, track.height, delta)
        shot.age += delta.toFloat()
        if (hit) {
            if (target != null && (course.custom || ProjectileInterception.isInFlight(target)) && combat.retireProjectile(target)) {
                if (course.custom && shot.damageModifiers.effects?.flight?.course?.expireIntercepted == true) {
                    target.remainingLife = 0.0
                    expire(target)
                } else target.intercepted = true
                runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation(
                    "intercepted",
                    projectileObservation(target),
                    interceptorUnitId = shot.sourceUnitId,
                )
                if (!course.custom) runtime.currentStepState.pendingSoundTriggers += SoundTriggerObservation("reforge:events/nuke-intercept", target.position, .8f)
            }
            if (course.custom) {
                runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("impact",projectileObservation(shot))
                combat.retireProjectile(shot)
                return
            }
            // The impact call can apply its own expanding area before removal. It has no later area ticks.
            val remaining = maxOf(0f, 75f - delta.toFloat())
            applyGroundArea(
                checkNotNull(shot.sourceOwnerId),
                track.launchTarget,
                0f,
                100f,
                60f,
                60f * (1f - remaining / 75f), shot.sourceUnitId,
            )
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("impact", projectileObservation(shot))
            combat.retireProjectile(shot)
        } else if (shot.remainingLife == 0.0) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation("expired", projectileObservation(shot))
            combat.retireProjectile(shot)
        }
    }

    private fun revealNuclearFog(projectile: MutableProjectile) {
        val ownerId = projectile.sourceOwnerId ?: runtime.currentStepState.units[projectile.sourceUnitId]?.ownerPlayerId ?: return
        projectile.revealFogPending = false
        if (runtime.currentScenario?.players?.none { it.playerId == ownerId } != false) return
        runtime.currentStepState.temporaryVision = runtime.currentStepState.temporaryVision +
            TemporaryVision(ownerId, projectile.position)
    }

    private fun updateDeathExplosion(projectile: MutableProjectile, delta: Double) {
        val area = checkNotNull(projectile.expansion)
        area.prepareHits(runtime.currentStepState)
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
        val sourceOwnerId = projectile.sourceOwnerId ?: runtime.currentStepState.units[projectile.sourceUnitId]?.ownerPlayerId
        val teams = combat.teamsByPlayer(checkNotNull(runtime.currentScenario).players)
        val team = sourceOwnerId?.let { teams[it] }
        val reuseScratch = !areaTargetScratchInUse
        val targets = if (reuseScratch) {
            areaTargetScratchInUse = true
            areaTargetScratch.clear()
            areaTargetScratch
        } else ArrayList(16)
        try {
            val px = projectile.position.x.toFloat()
            val py = projectile.position.y.toFloat()
            val pHeight = projectile.height.toFloat()
            val curRadiusSq = area.radius * area.radius
            runtime.currentStepState.spatialIndex.forEachInAllLayersCenterBoxUnordered(projectile.position, area.radius.toDouble() + 1.0) { target ->
                if (!target.alive || target.carriedBy != null || target.health == null || area.hasHit(target) ||
                    target.height.toFloat() < -5f && pHeight >= -2f ||
                    !area.profile.nuclear && sourceOwnerId != null && target.ownerPlayerId != sourceOwnerId && team != null &&
                    teams[target.ownerPlayerId] == team
                ) return@forEachInAllLayersCenterBoxUnordered
                val squared = GroundMath.square(px, py, target.position.x.toFloat(), target.position.y.toFloat())
                require(squared.isFinite()) { "Death area geometry must remain finite" }
                if (squared > curRadiusSq) return@forEachInAllLayersCenterBoxUnordered
                targets.add(target)
            }
            if (targets.size > 1) combat.targetOrder.sort(targets)
            for (i in 0 until targets.size) {
                val target = targets[i]
                if (!target.alive || area.hasHit(target)) continue
                val squared = GroundMath.square(px, py, target.position.x.toFloat(), target.position.y.toFloat())
                val distance = GroundMath.sqrt(squared)
                if (distance > area.radius) continue
                area.recordHit(target)
                val falloff = minOf(1f, ((1f - distance / area.profile.radius).toDouble() + .1).toFloat())
                applyDamage(target, (area.profile.damage * falloff).toDouble(), killerPlayerId = sourceOwnerId, sourceId = projectile.sourceUnitId)
            }
        } finally {
            if (reuseScratch) {
                areaTargetScratch.clear()
                areaTargetScratchInUse = false
            }
        }
        if (area.remaining == 0f) {
            runtime.currentStepState.pendingProjectileEvents += ProjectileEventObservation(
                if (area.profile.nuclear) "area-ended" else "impact",
                projectileObservation(projectile),
            )
            combat.retireProjectile(projectile)
        }
    }

    private fun retargetMissile(shot: MutableProjectile) {
        val profile = checkNotNull(shot.missile)
        val source = runtime.currentStepState.units[shot.sourceUnitId] ?: return
        if (source.combat == null) return
        val teams = combat.teamsByPlayer(checkNotNull(runtime.currentScenario).players)
        val preferred = runtime.currentStepState.units[source.combat?.targetId]?.takeIf { it.alive }
            ?: runtime.currentStepState.units[source.attackCommand?.targetUnitId]?.takeIf { it.alive }
        val x = shot.position.x.toFloat() + GroundMath.cos(shot.missileRawAz) * profile.retargetForward
        val y = shot.position.y.toFloat() + GroundMath.sin(shot.missileRawAz) * profile.retargetForward
        var nearest = profile.retargetRadius * profile.retargetRadius
        var chosen: MutableUnit? = null
        val mapForRetarget = checkNotNull(runtime.currentScenario).map
        for (candidate in checkNotNull(runtime.currentStepState.missileTargets).candidates(x, y, profile.retargetRadius, runtime.currentStepState.units)) {
            if (!candidate.alive || candidate.carriedBy != null || candidate.health == null ||
                com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(candidate.ownerPlayerId) ||
                PlayableZoneRuntime.isUnitDormant(candidate, runtime.currentStepState.units, mapForRetarget) ||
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
        val ownTeam = combat.teamsByPlayer(input.players)[owner]
        if (!combat.hasHostileOwnerBoxInRange(owner, ownTeam, center, 121.0 + 64.0, input.players)) {
            return
        }
        var nearest = 120.0 * 120.0
        var chosen: MutableUnit? = null
        val scratch = retargetCandidateScratch
        scratch.clear()
        try {
            runtime.currentStepState.spatialIndex.forEachInAllLayersCenterBoxUnordered(center, 121.0) { candidate ->
                if (!candidate.alive || candidate.carriedBy != null || candidate.health == null) return@forEachInAllLayersCenterBoxUnordered
                if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(candidate.ownerPlayerId)) return@forEachInAllLayersCenterBoxUnordered
                if (PlayableZoneRuntime.isUnitDormant(candidate, runtime.currentStepState.units, input.map)) return@forEachInAllLayersCenterBoxUnordered
                if (candidate.ownerPlayerId == owner) return@forEachInAllLayersCenterBoxUnordered
                if (source == null) {
                    if (!CombatTargetQuery.isEnemy(owner, candidate, input.players) ||
                        !CombatTargetQuery.weaponAllows(candidate, checkNotNull(attachmentMount).weapon)
                    ) return@forEachInAllLayersCenterBoxUnordered
                } else {
                    val eligible = if (source.definition.attachmentModule?.empty == true) {
                        candidate.definition.attachmentModule?.empty != true && !CombatTargetQuery.isUnderwater(candidate)
                    } else CombatTargetQuery.canAttackAirCategory(source, candidate, input.map)
                    if (!eligible) return@forEachInAllLayersCenterBoxUnordered
                    if (weapon == null) {
                        // The old mount index can fall outside the source's new form after a conversion.
                        if (!CombatTargetQuery.isEnemy(source, candidate, input.players)) return@forEachInAllLayersCenterBoxUnordered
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
                    ) return@forEachInAllLayersCenterBoxUnordered
                }
                val distance = ScreenPlane.distanceSquared(center, candidate.position)
                require(distance.isFinite()) { "Ordinary missile search distance must remain finite" }
                if (distance >= 120.0 * 120.0) return@forEachInAllLayersCenterBoxUnordered
                scratch.add(candidate)
            }
            if (scratch.size > 1) combat.targetOrder.sort(scratch)
            for (i in 0 until scratch.size) {
                val candidate = scratch[i]
                val distance = ScreenPlane.distanceSquared(center, candidate.position)
                if (distance < nearest || candidate === preferred) {
                    chosen = candidate
                    nearest = distance
                }
            }
        } finally {
            scratch.clear()
        }
        chosen?.let { shot.targetUnitId = it.unitId }
    }

    private fun applyOrdinarySplash(projectile: MutableProjectile) {
        val profile = checkNotNull(projectile.splash)
        val owner = checkNotNull(projectile.sourceOwnerId)
        val players = checkNotNull(runtime.currentScenario).players
        val teams = combat.teamsByPlayer(players)
        val team = teams[owner]
        if (!combat.hasHostileOwnerBoxInRange(owner, team, projectile.position, profile.radius.toDouble() + 65.0, players, includePassive = true)) {
            return
        }
        val x = projectile.position.x.toFloat()
        val y = projectile.position.y.toFloat()
        val height = projectile.height.toFloat()
        val radiusSq = profile.radius * profile.radius
        val reuseScratch = !areaTargetScratchInUse
        val targets = if (reuseScratch) {
            areaTargetScratchInUse = true
            areaTargetScratch.clear()
            areaTargetScratch
        } else ArrayList(16)
        try {
            runtime.currentStepState.spatialIndex.forEachInAllLayersCenterBoxUnordered(projectile.position, profile.radius.toDouble() + 1.0) { target ->
                if (!target.alive || target.carriedBy != null || target.health == null || target.ownerPlayerId == owner ||
                    (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(owner) &&
                        com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(target.ownerPlayerId)) ||
                    team != null && teams[target.ownerPlayerId] == team
                ) return@forEachInAllLayersCenterBoxUnordered
                if (CombatTargetQuery.isFlying(target) != (height >= 5f) ||
                    target.height.toFloat() < -5f && height >= -2f
                ) return@forEachInAllLayersCenterBoxUnordered
                val squared = GroundMath.square(x, y, target.position.x.toFloat(), target.position.y.toFloat())
                require(squared.isFinite()) { "Ordinary splash geometry must remain finite" }
                if (squared > radiusSq) return@forEachInAllLayersCenterBoxUnordered
                targets.add(target)
            }
            if (targets.size > 1) combat.targetOrder.sort(targets)
            for (i in 0 until targets.size) {
                val target = targets[i]
                if (!target.alive) continue
                val squared = GroundMath.square(x, y, target.position.x.toFloat(), target.position.y.toFloat())
                val distance = GroundMath.sqrt(squared)
                if (distance > profile.radius) continue
                val falloff = if (profile.radius == 0f) 1f else minOf(1f, ((1f - distance / profile.radius).toDouble() + .1).toFloat())
                applyDamage(target, (profile.damage * falloff).toDouble(), projectile.damageModifiers, killerPlayerId = owner, sourceId = projectile.sourceUnitId)
            }
        } finally {
            if (reuseScratch) {
                areaTargetScratch.clear()
                areaTargetScratchInUse = false
            }
        }
    }

    private fun applyAreaDamage(projectile: MutableProjectile) {
        val ground = checkNotNull(projectile.ground)
        val profile = ground.profile
        val center = if (profile.resolveAtSnapshot) Position(ground.x.toDouble(), ground.y.toDouble()) else projectile.position
        val height = if (profile.resolveAtSnapshot) ground.height else projectile.height.toFloat()
        val owner = projectile.sourceOwnerId ?: runtime.currentStepState.units[projectile.sourceUnitId]?.ownerPlayerId ?: return
        applyGroundArea(owner, center, height, profile.areaDamage, profile.areaRadius, profile.areaRadius, projectile.sourceUnitId, projectile.damageModifiers)
    }

    private fun applyGroundArea(owner: String, center: Position, height: Float, damage: Float, radius: Float, currentRadius: Float, sourceId: String? = null,
                                modifiers: ProjectileDamageModifiers = ProjectileDamageModifiers()) {
        val players = checkNotNull(runtime.currentScenario).players
        val teams = combat.teamsByPlayer(players)
        val team = teams[owner]
        if (!combat.hasHostileOwnerBoxInRange(owner, team, center, currentRadius.toDouble() + 65.0, players, includePassive = true)) {
            return
        }
        val x = center.x.toFloat()
        val y = center.y.toFloat()
        val currentRadiusSq = currentRadius * currentRadius
        val reuseScratch = !areaTargetScratchInUse
        val targets = if (reuseScratch) {
            areaTargetScratchInUse = true
            areaTargetScratch.clear()
            areaTargetScratch
        } else ArrayList(16)
        try {
            runtime.currentStepState.spatialIndex.forEachInAllLayersCenterBoxUnordered(center, currentRadius.toDouble() + 1.0) { target ->
                if (!target.alive || target.carriedBy != null || target.health == null || target.ownerPlayerId == owner ||
                    (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(owner) &&
                        com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(target.ownerPlayerId)) ||
                    team != null && teams[target.ownerPlayerId] == team
                ) return@forEachInAllLayersCenterBoxUnordered
                if (CombatTargetQuery.isFlying(target) != (height >= 5f) ||
                    target.height.toFloat() < -5f && height >= -2f
                ) return@forEachInAllLayersCenterBoxUnordered
                val distanceSquared = GroundMath.square(x, y, target.position.x.toFloat(), target.position.y.toFloat())
                require(distanceSquared.isFinite()) { "Area geometry must remain finite" }
                if (distanceSquared > currentRadiusSq) return@forEachInAllLayersCenterBoxUnordered
                targets.add(target)
            }
            if (targets.size > 1) combat.targetOrder.sort(targets)
            for (i in 0 until targets.size) {
                val target = targets[i]
                if (!target.alive) continue
                val distanceSquared = GroundMath.square(x, y, target.position.x.toFloat(), target.position.y.toFloat())
                val distance = GroundMath.sqrt(distanceSquared)
                if (distance > currentRadius) continue
                val falloff = if (radius == 0f) 1f else minOf(1f, ((1f - distance / radius).toDouble() + .1).toFloat())
                applyDamage(target, (damage * falloff).toDouble(), modifiers, killerPlayerId = owner, sourceId = sourceId)
            }
        } finally {
            if (reuseScratch) {
                areaTargetScratch.clear()
                areaTargetScratchInUse = false
            }
        }
    }

    /** Direct and area hits share damage, death, queue refunds and later building-layer removal. */
    private fun applyDamage(
        target: MutableUnit,
        damage: Double,
        modifiers: ProjectileDamageModifiers = ProjectileDamageModifiers(),
        killerPlayerId: String? = null,
        sourceId: String? = null,
    ): Double {
        if (!target.alive || target.deathPending || target.health == null || target.exhibitionPedestal) return 0.0
        val rules = target.definition.rules
        if (rules?.immune == true || runtime.currentStepState.slots.overlay(target)?.invulnerable == true) return 0.0
        if (rules != null && rules.attackers.isNotEmpty()) {
            val source = sourceId?.let(runtime.currentStepState.units::get) ?: return 0.0
            if (rules.attackers.none { runtime.currentStepState.slots.hasTag(source, it) }) return 0.0
        }
        val currentMap = runtime.currentScenario?.map
        if (currentMap != null && PlayableZoneRuntime.isUnitDormant(target, runtime.currentStepState.units, currentMap)) return 0.0
        if (damage < 0 && modifiers.effects != null) return extended.heal(target,damage)
        require(damage.isFinite() && damage >= 0.0) { "Damage must remain finite and nonnegative" }
        val attachment = target.attachment
        val policy = attachment?.slot?.policy
        if (policy != null && !policy.attackable) return 0.0
        val incoming = if (attachment != null && (policy == null || policy.redirect)) {
            val parent = runtime.currentStepState.units[attachment.parentId]?.takeIf { it.alive && !it.reclaimed } ?: return 0.0
            if (policy != null && !policy.shieldOnly) return applyDamage(parent, damage, modifiers, killerPlayerId, sourceId)
            if (runtime.currentStepState.slots.overlay(parent)?.invulnerable == true) return 0.0
            val remainder = damageAfterShield(parent, damage, modifiers)
            if (target.definition.attachmentModule?.empty == true) return 0.0
            remainder
        } else damage
        val before = checkNotNull(target.health)
        val data = runtime.currentStepState.slots.overlay(target)
        val shieldBefore = target.shield
        val targetDamage = incoming * (data?.stats?.taken ?: 1.0) * if (target.definition.building != null ||
            target.definition.directHitTargetKind == DirectHitTargetKind.NATIVE_BUILDING
        ) modifiers.building else 1.0
        val armor = target.definition.durability?.armor
        val reduction = runtime.currentStepState.slots.overlay(target)?.stats?.armour ?: armor?.reduction ?: 0.0
        val minimum = armor?.minimumDamage ?: 1.0
        val armoredDamage = if (reduction > modifiers.piercing && targetDamage > minimum)
            maxOf(minimum, targetDamage - (reduction - modifiers.piercing)) else targetDamage
        val constructionDamage = if (target.constructionProgress < 1f) armoredDamage * 1.75 else armoredDamage
        require(constructionDamage.isFinite()) { "Construction damage must remain finite" }
        val applied = target.definition.durability?.maxDamagePerHit?.let { minOf(constructionDamage, it) } ?: constructionDamage
        val rawAfter = maxOf(0.0, before - damageAfterShield(target, applied, modifiers) * (modifiers.effects?.flight?.course?.hull ?: 1.0))
        val after = if (data?.traits?.invulnerable == true) {
            maxOf(minOf(1.0, before), rawAfter)
        } else if (target.immortalTarget) {
            maxOf(maxOf(1.0, checkNotNull(target.definition.maximumHealth) * 0.35), rawAfter)
        } else {
            rawAfter
        }
        if (data?.traits != null && (after < before || target.shield < shieldBefore)) {
            data.hitStep = runtime.currentRecordingStepIndex.coerceAtLeast(0L)
        }
        target.health = if (rules?.immortal == true && after == 0.0) Double.MIN_VALUE else after
        runtime.currentStepState.modBus?.let { bus ->
            val source = sourceId?.let(runtime.currentStepState.units::get)
            bus.damaged(runtime.currentStepState,target,source,modifiers.effects?.tags.orEmpty())
            if (!target.alive && source != null) bus.killed(runtime.currentStepState.slots, source, target)
        }
        if (after < before) target.sandboxPreservesPositiveAttachmentHealth = false
        runtime.currentStepState.pendingEvents += Event("unit-damaged", target.unitId)
        if (killerPlayerId != null && com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(target.ownerPlayerId)) {
            val sc = runtime.currentScenario
            if (sc != null) {
                com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.provokeOnSourcedHit(
                    state = runtime.currentStepState,
                    target = target,
                    sourceOwnerId = killerPlayerId,
                    players = sc.players,
                    scenario = sc,
                )
            }
        }
        if (!target.alive && (attachment == null || policy != null)) processDeath(target, killerPlayerId, sourceId)
        return before - after
    }

    internal fun applyPrimitiveDamage(target: MutableUnit, amount: Double, sourceOwnerId: String? = null, piercing: Double = 0.0, sourceId: String? = null): Double =
        applyDamage(target, amount, ProjectileDamageModifiers(piercing = piercing), killerPlayerId = sourceOwnerId, sourceId = sourceId)

    private fun damageAfterShield(target: MutableUnit, applied: Double, modifiers: ProjectileDamageModifiers): Double =
        UnitShield.damage(target, applied, modifiers) { runtime.currentStepState.pendingEvents += Event("shield-damaged", target.unitId) }

    fun processDeath(target: MutableUnit, killerPlayerId: String? = null, sourceId: String? = null) {
        target.factoryExitPhasing = false
        val stepState = runtime.currentStepState
        target.definition.rules?.deathTurret?.let { combat.fireAtPoint(target, it, null, target.position) }
        stepState.returnResources(target)
        if (stepState.modBus?.deferRelease(target, sourceId?.let(stepState.units::get)) != true) stepState.slots.release(target)
        val scriptBus = stepState.dynamicRules.currentScriptBusStateOrNull()
        if (scriptBus != null) {
            scriptBus.forgetUnitHealth(target.objectId)
            if (scriptBus.hasUnitDiedTriggers && target.attachment == null) {
                scriptBus.recordUnitDeath(target, stepState.scriptSidecar.tagsOf(target.unitId))
            }
        }
        stepState.scriptSidecar.removeUnit(target.unitId)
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
        if (target.definition.attachmentLayout?.generic == true)
            UnitAttachments.detachOnDeath(stepState, target) { processDeath(it, killerPlayerId) }
        val cargoIds = target.transportState?.passengerIds
        Transport.onDeath(target, runtime.currentStepState.units, checkNotNull(runtime.currentScenario).map, deferCargo = NautilusMotion.slowDeath(target),
            world = runtime.currentStepState, input = runtime.currentScenario)
        runtime.currentStepState.spatialIndex.remove(target.unitId)
        for (cid in target.attachmentIds.values) runtime.currentStepState.spatialIndex.remove(cid)
        if (cargoIds != null) {
            for (cid in cargoIds) {
                runtime.currentStepState.units[cid]?.let { passenger ->
                    runtime.currentStepState.spatialIndex.relocate(passenger)
                    if (passenger.nativeTransportPlacement) {
                        runtime.currentStepState.hasVisibilityMetadataUnits = true
                    }
                }
            }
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
        target.tacticalCombatTargetId = null
        target.lastAttackPathAttemptStep = null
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
        if (!target.reclaimed && target.attachment == null) {
            stepState.wreckDeathSteps.putIfAbsent(target.unitId, runtime.currentRecordingStepIndex)
        }
        val scenario = runtime.currentScenario
        if (scenario != null &&
            target.attachment == null &&
            target.definition.building != null &&
            !target.reclaimed &&
            BuildingWork.isReady(target) &&
            killerPlayerId != null &&
            killerPlayerId != target.ownerPlayerId &&
            !MatchRuleEngine.areAllies(scenario, target.ownerPlayerId, killerPlayerId)
        ) {
            stepState.destroyedBuildingLog = stepState.destroyedBuildingLog.recordDestroyed(
                ownerPlayerId = target.ownerPlayerId,
                position = target.position,
                typeId = target.typeId,
                destroyedAtStep = runtime.currentRecordingStepIndex,
            )
        }
        runtime.onUnitDestroyed(target, killerPlayerId)
        combat.emitWorldSound(target.definition.deathSound, target.position)
        runtime.currentStepState.pendingEvents += Event("unit-died", target.unitId)
        target.definition.deathExplosion?.takeIf {
            target.definition.rules?.explode != false && target.constructionProgress >= 1f && (!it.nuclear || checkNotNull(runtime.currentScenario).nukesEnabled)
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
                sourceOwnerId = target.ownerPlayerId,
            )
            combat.registerProjectile(explosion)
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
        projectile.worldId,
    )
}

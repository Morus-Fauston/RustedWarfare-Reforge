package com.rustedwarfare.reforge.core.sim.combat
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.AssembledWeapon
import com.rustedwarfare.reforge.core.content.CustomBallisticProfile
import com.rustedwarfare.reforge.core.content.LinearProjectileAcceleration
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.content.ProjectileInterceptionProfile
import com.rustedwarfare.reforge.core.content.ProjectileProfile
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/** Keeps the last target pose without sharing a mutable projectile across candidate steps. */
internal data class InterceptionCourse(
    val targetId: Long,
    val launchTarget: Position,
    val position: Position,
    val height: Float,
    val custom: Boolean = false,
)

internal object ProjectileInterception {
    private val groundRanges = ProjectileInterceptionProfile(1000f, 2200f, 50f)
    private val groundRound = ProjectileProfile(
        600.0,
        99999.0,
        .2,
        nonDeflectable = true,
        acceleration = LinearProjectileAcceleration(6.5, .05),
        ballistic = CustomBallisticProfile(80f, 110f),
    )

    private fun navalWeaponSlot(unit: MutableUnit): AssembledWeapon? {
        val assembly = unit.definition.combat?.weaponAssembly ?: return null
        val idx = assembly.interceptionSlotIndex
        return if (idx >= 0) assembly.slots[idx] else null
    }

    private fun isReserved(projectiles: List<MutableProjectile>, targetId: Long): Boolean {
        for (i in 0 until projectiles.size) {
            if (projectiles[i].interception?.targetId == targetId) return true
        }
        return false
    }

    fun target(
        unit: MutableUnit,
        projectiles: List<MutableProjectile>,
        units: Map<String, MutableUnit>,
        players: List<Player>,
        inFlightNuclearCount: Int = -1,
        tagged: ProjectileInterceptionProfile? = null,
    ): MutableProjectile? {
        if (inFlightNuclearCount == 0) return null
        val module = unit.definition.attachmentModule?.interception
        val stock = if (module != null) unit.attachmentInterceptor.ammo else unit.ordnance.ammo
        if (tagged == null && (stock == 0 || module != null && unit.attachmentInterceptor.offline)) return null
        val profile = tagged ?: when {
            module != null -> module
            unit.definition.nuclearSilo?.kind == NuclearSiloKind.INTERCEPTOR -> groundRanges
            else -> navalWeaponSlot(unit)?.definition?.interception ?: return null
        }
        val team = CombatTargetQuery.teamId(unit, players)
        val x = unit.position.x.toFloat()
        val y = unit.position.y.toFloat()
        val trackSq = profile.trackingRange * profile.trackingRange
        val landSq = profile.landingRange * profile.landingRange
        for (i in projectiles.size - 1 downTo 0) {
            val shot = projectiles[i]
            if (tagged != null) {
                if (shot.instant || shot.interception != null || shot.intercepted || shot.hitApplied || shot.remainingLife <= 0) continue
                val tags = shot.damageModifiers.effects?.tags.orEmpty()
                if (profile.tags.none { it in tags || it == "nuke" && shot.nukeTagged }) continue
            } else if (!isInFlight(shot)) continue
            val ground = shot.nuclearTarget ?: if (shot.nukeTagged || tagged != null) {
                shot.ground?.let { Position(it.x.toDouble(), it.y.toDouble()) } ?: units[shot.targetUnitId]?.position
            } else null
            if (ground == null || !shot.alive) continue
            if (shot.height.toFloat() <= profile.minimumHeight) continue
            if (isReserved(projectiles, shot.objectId)) continue
            val sourceOwner = shot.sourceOwnerId ?: units[shot.sourceUnitId]?.ownerPlayerId
            if (sourceOwner != null && (sourceOwner == unit.ownerPlayerId ||
                    team != null && players.firstOrNull { it.playerId == sourceOwner }?.teamId == team)
            ) continue
            if (GroundMath.square(x, y, shot.position.x.toFloat(), shot.position.y.toFloat()) < trackSq &&
                GroundMath.square(x, y, ground.x.toFloat(), ground.y.toFloat()) < landSq
            ) {
                return shot
            }
        }
        return null
    }

    fun isInFlight(shot: MutableProjectile): Boolean =
        shot.nukeTagged && !shot.hitApplied && !shot.intercepted && shot.remainingLife > 0.0

    fun launch(unit: MutableUnit, target: MutableProjectile, id: Long): MutableProjectile {
        val module = unit.definition.attachmentModule?.interception != null
        val navalSlot = navalWeaponSlot(unit)
        val naval = navalSlot?.definition
        val round = naval?.projectile ?: groundRound
        val muzzle = if (navalSlot == null) {
            val offset = ScreenPlane.displacement(unit.heading, if (module) 1.0 else 11.0)
            Position(unit.position.x + offset.x, unit.position.y + offset.y)
        } else {
            val assembly = checkNotNull(unit.definition.combat).weaponAssembly
            NamedWeaponRuntime.muzzleSlot(unit, assembly, navalSlot, checkNotNull(unit.namedWeaponSlots)[navalSlot.index])
        }
        val heading = ScreenPlane.desired(muzzle, target.position)
        val state = unit.ordnance
        if (module) {
            unit.attachmentInterceptor = unit.attachmentInterceptor.copy(ammo = unit.attachmentInterceptor.ammo - 1)
        } else {
            unit.ordnance = if (naval == null) {
                state.copy(ammo = state.ammo - 1, interceptorFireAge = 0f, doorBlendBase = state.doors)
            } else {
                state.copy(ammo = state.ammo - 1)
            }
        }
        return MutableProjectile(
            id,
            unit.unitId,
            null,
            muzzle,
            heading,
            round.life,
            Position(0.0, 0.0),
            0f,
            round.speed,
            round.directDamage,
            height = unit.height,
            nonDeflectable = round.nonDeflectable,
            sourceWeaponName = naval?.name ?: "silo",
            acceleration = round.acceleration,
            ballistic = round.ballistic,
            appearance = ProjectileAppearance.INTERCEPTOR,
            alwaysVisibleInFog = true,
            interception = InterceptionCourse(
                target.objectId,
                target.position,
                target.position,
                target.height.toFloat(),
            ),
            sourceOwnerId = unit.ownerPlayerId,
        )
    }
}

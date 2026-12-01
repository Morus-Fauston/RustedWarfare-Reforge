package com.rustedwarfare.reforge.core.content

import java.nio.file.Path

/**
 * Capability-driven admission for lightweight scout/maintenance units and ground-launch payloads
 * (ENG-P021-002 / ADR-017). Retains legacy fixture constructors solely for frozen `v1` reader tests.
 */
internal object ScoutBotRules {
    const val LAND = "robotCrab"
    const val WATER = "robotCrabWater"
    const val OFFLINE_UNIT_CAP = 1000
    val ids = setOf(LAND, WATER)
    val energy = EnergyProfile(1f, -.0005f, -.0005f, false, dieOnZero = true)
    val build = BuildProfile(700L, .002f)
    val builder = BuilderProfile(emptyList(), range = 110f, repairRate = .4f, buildSpeedMultiplier = .4f, mainNanoTurret = "1")
    val height = GroundHeightProfile(.1f)

    fun movement(water: Boolean) = MovementProfile(MovementType.OVER_CLIFF_WATER, if (water) .6 else 1.0,
        1.0, 1.0, 4.0, if (water) .2 else .5, false, false, 0.0, if (water) 45 else 35)

    fun actions(water: Boolean): CustomActionsProfile {
        val target = if (water) LAND else WATER
        val condition = if (water) AutomaticActionCondition.NOT_OVER_WATER else AutomaticActionCondition.OVER_WATER
        val name = if (water) "notOverWater" else "overWater"
        return CustomActionsProfile(listOf(CustomActionDefinition(name, "${target}_0", target, 0f, null,
            automatic = condition, visible = false)))
    }

    fun combat(water: Boolean, turret: Path, dead: Path?): CombatProfile {
        val shot = ProjectileProfile(17.0, 70.0, 6.0)
        val recoil = WeaponRecoil(-2.0, 4.0, 6.0)
        val guns = listOf(
            NamedWeaponDefinition("1", "1", shot, TurretMount(), 50.0, 8.0, 4.0, 0.0, null, 1.0,
                recoil = WeaponRecoil(0.0), canShoot = false, canAttackLandUnits = false, invisible = true, warmup = 30.0),
            NamedWeaponDefinition("2", "1", shot, TurretMount(0.0, if (water) -.5 else -2.0), 50.0, 7.0, 4.0, 0.0,
                turret, 1.0, recoil = recoil, fireSound = FireSoundProfile.SCOUT_PLASMA, canAttackFlyingUnits = true))
        return CombatProfile(650.0, 110.0, 50.0, 7.0, 4.0, 0.0, shot, turret, dead, 1.0,
            recoil = recoil, namedWeapons = WeaponCatalog(guns), rotateWithBody = true)
    }

    fun mech(water: Boolean, leg: Path, foot: Path): MechDefinition {
        val points = if (water) listOf(-4 to -2, 4 to -2, -4 to 5, 4 to 5, -4 to -10, 4 to -10)
            else listOf(-13 to 0, 13 to 0, -13 to 4, 13 to 4, -13 to -6, 13 to -6)
        val mounts = listOf(-2 to 0, 2 to 0, -5 to 4, 5 to 4, -5 to -6, 5 to -6)
        return MechDefinition(MechBodyDefinition(0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0),
            points.zip(mounts).map { (position, mount) ->
                MechLegDefinition(position.first.toDouble(), position.second.toDouble(), mount.first.toDouble(), mount.second.toDouble(),
                    if (water) .4 else 3.7, 0.0, 7.0, if (water) .4 else 1.0, 5.0, 10.0, .4,
                    leg, foot, 0.0, hardLimit = if (water) 18.0 else 28.0, maximumMovingLegs = 6, lockMovement = water)
            }, MechKind.SIX_LEGGED)
    }

    /** Orthogonal admission for a lightweight scout/maintenance profile (`MaintenanceProfile.SCOUT_BOT`). */
    fun supports(unit: UnitDefinition): Boolean {
        if (unit.maintenance != MaintenanceProfile.SCOUT_BOT) return false
        val maxHp = unit.maximumHealth ?: return false
        val work = unit.builder ?: return false
        return unit.radius.isFinite() && unit.radius > 0.0 &&
            unit.displayRadius.isFinite() && unit.displayRadius > 0.0 &&
            unit.totalFrames > 0 && unit.imageScale.isFinite() && unit.imageScale > 0.0 &&
            maxHp.isFinite() && maxHp > 0.0 &&
            unit.fogOfWarSightRange >= 0 &&
            unit.movement.type != MovementType.NONE &&
            unit.movement.moveSpeed.isFinite() && unit.movement.moveSpeed > 0.0 &&
            work.range.isFinite() && work.range > 0f && work.range <= 500f &&
            work.buildingTypeIds.isEmpty() && work.nanoConstructionTypes.isEmpty() &&
            work.repairRate.isFinite() && work.repairRate >= 0f && work.repairRate <= 10f &&
            work.preparation.isFinite() && work.preparation >= 0f &&
            work.decay.isFinite() && work.decay >= 0f &&
            work.buildSpeedMultiplier.isFinite() && work.buildSpeedMultiplier > 0f &&
            work.buildingRangeBonus.isFinite() && work.buildingRangeBonus in 0f..500f &&
            work.independentNanoTurnSpeed?.let { it.isFinite() && it > 0f } != false &&
            (work.mainNanoTurret == null || work.mainNanoTurret in unit.combat?.namedWeapons?.byName.orEmpty()) &&
            unit.mech?.isValid() != false &&
            unit.building == null && unit.production == null && unit.construction == null &&
            unit.upgrades == null && unit.transport == null &&
            unit.attachmentLayout == null && unit.attachmentModule == null &&
            unit.nuclearSilo == null
    }

    /** Orthogonal admission for any mobile unit spawned as a ground-launch payload. */
    fun supportsPayload(unit: UnitDefinition): Boolean {
        val maxHp = unit.maximumHealth ?: return false
        return unit.radius.isFinite() && unit.radius > 0.0 &&
            unit.displayRadius.isFinite() && unit.displayRadius > 0.0 &&
            maxHp.isFinite() && maxHp > 0.0 &&
            unit.movement.type != MovementType.NONE &&
            unit.movement.moveSpeed.isFinite() && unit.movement.moveSpeed > 0.0 &&
            unit.building == null && unit.attachmentLayout == null && unit.attachmentModule == null &&
            unit.nuclearSilo == null &&
            (unit.maintenance != MaintenanceProfile.SCOUT_BOT || supports(unit))
    }
}

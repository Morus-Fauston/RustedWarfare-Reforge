package com.rustedwarfare.reforge.core.content

/**
 * Capability-driven qualification for submersible amphibious carrier units (ENG-P021-002 / ADR-017).
 * Retains geometry/action helpers exclusively for frozen legacy `v1` fixtures while removing all
 * unit-ID and fixed-stat fingerprint locks from runtime admission (`supports` / `acceptsProduct`).
 */
internal object NautilusRules {
    val attachments = listOf(-6.0 to 6.0, 6.0 to 6.0, -6.0 to 26.0, 6.0 to 26.0, -2.0 to -20.0, 2.0 to -20.0)
    fun feet(land: Boolean): List<Pair<Double, Double>> = if (land)
        listOf(-20.0 to 0.0, 20.0 to 0.0, -20.0 to 34.0, 20.0 to 34.0, -14.0 to -25.0, 14.0 to -25.0)
        else listOf(-6.0 to 0.0, 6.0 to 0.0, -6.0 to 34.0, 6.0 to 34.0, -4.0 to -25.0, 4.0 to -25.0)

    fun legs(id: String, leg: java.nio.file.Path, foot: java.nio.file.Path): MechDefinition {
        val land = id == "nautilusSubmarineLand"
        return MechDefinition(MechBodyDefinition(0.0, 1.0, 0.0, 180.0, 0.0, 0.0, 0.0, 0),
            feet(land).mapIndexed { index, position ->
                val attach = attachments[index]
                MechLegDefinition(position.first, position.second, attach.first, attach.second,
                    if (land) 1.5 else .3, 0.0, 3.0, .3, 10.0, 20.0, 1.0, leg, foot, 20.0,
                    lockMovement = !land)
            }, MechKind.SIX_LEGGED)
    }

    fun actions(id: String): CustomActionsProfile {
        val sub = id == "nautilusSubmarine"
        val land = id == "nautilusSubmarineLand"
        return CustomActionsProfile(listOf(
            CustomActionDefinition("surface", "nautilusSubmarineSurface_${if (sub) 5 else 6}", "nautilusSubmarineSurface",
                1000f, null, canPlayerCancel = true, visible = sub, cannotMove = true, highPriority = true),
            CustomActionDefinition("dive", "nautilusSubmarine_${if (sub) 6 else 7}", "nautilusSubmarine",
                1f / 270f, null, canPlayerCancel = true, visible = !sub && !land, cannotMove = true,
                highPriority = true, requiresOverWater = true),
            CustomActionDefinition("launchScoutBot", "claunchScoutBot", null, 1f / 210f, null, cooldown = 29999,
                canPlayerCancel = true, visible = !sub, cannotMove = true,
                groundLaunch = GroundLaunchProfile("botTurret", 250L, 500.0, MovementType.HOVER, ScoutBotRules.LAND)),
            NavalInterceptionRules.ammunition(6000L, .00025f, 4)) +
            (if (land) listOf(CustomActionDefinition("trigger_onWater", "nautilusSubmarineSurface_8", "nautilusSubmarineSurface",
                1000f, null, automatic = AutomaticActionCondition.OVER_WATER, visible = false)) else emptyList()) +
            CustomActionDefinition("trigger_onLand", "nautilusSubmarineLand_${if (land) 12 else 11}", "nautilusSubmarineLand",
                1000f, null, automatic = AutomaticActionCondition.NOT_OVER_WATER, visible = false))
    }

    fun acceptsProduct(d: UnitDefinition): Boolean {
        val build = d.build ?: return false
        val maxHp = d.maximumHealth ?: return false
        return build.price >= 0L && build.rate.isFinite() && build.rate > 0f &&
            d.movement.type in setOf(MovementType.WATER, MovementType.HOVER, MovementType.OVER_CLIFF_WATER) &&
            d.radius.isFinite() && d.radius > 0.0 &&
            d.displayRadius.isFinite() && d.displayRadius > 0.0 &&
            maxHp.isFinite() && maxHp > 0.0 &&
            d.transportSlots > 0 &&
            d.building == null && d.transport == null &&
            d.attachmentLayout == null && d.attachmentModule == null
    }

    fun supports(d: UnitDefinition): Boolean {
        if (d.transport != TransportProfile.NAUTILUS_SUBMERGED || d.transportSettings != null) return false
        val maxHp = d.maximumHealth ?: return false
        val validProduction = d.production?.let {
            it.exitProfile == FactoryExitProfile.CUSTOM_NAUTILUS &&
                it.unitTypeIds.isNotEmpty() &&
                it.unitTypeIds.distinct().size == it.unitTypeIds.size &&
                it.speedMultiplier.isFinite() && it.speedMultiplier > 0f
        } ?: true
        return d.radius.isFinite() && d.radius > 0.0 &&
            d.displayRadius.isFinite() && d.displayRadius > 0.0 &&
            d.totalFrames > 0 && d.imageScale.isFinite() && d.imageScale > 0.0 &&
            maxHp.isFinite() && maxHp > 0.0 &&
            d.durability?.maxDamagePerHit == null &&
            d.movement.type in setOf(MovementType.WATER, MovementType.HOVER, MovementType.OVER_CLIFF_WATER) &&
            d.movement.moveSpeed.isFinite() && d.movement.moveSpeed > 0.0 &&
            d.techLevel in 1..3 && d.fogOfWarSightRange >= 0 &&
            d.transportSlots >= 0 && validProduction &&
            d.mech?.isValid() != false &&
            d.building == null && d.builder == null && d.construction == null &&
            d.upgrades == null && d.rotor == null && d.fixedUnderwaterTarget == null &&
            d.submarine == null && d.amphibiousJet == null &&
            d.attachmentLayout == null && d.attachmentModule == null &&
            !d.authoredWaterCombat && d.nuclearSilo == null
    }
}

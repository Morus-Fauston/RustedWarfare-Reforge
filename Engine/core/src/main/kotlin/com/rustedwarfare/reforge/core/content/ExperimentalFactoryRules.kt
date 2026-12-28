package com.rustedwarfare.reforge.core.content

/**
 * Capability-driven admission for heavy experimental factories (ENG-P021-002 / ADR-017).
 *
 * Enforces orthogonal structural invariants with zero hardcoded unit IDs or fixed HP/price/radius
 * fingerprints, while preserving the explicit ADR-017 rule excluding `experimentalGunship*` from
 * experimental factory production menus.
 */
internal object ExperimentalFactoryRules {
    private val EXCLUDED_MENU_UNITS = setOf("experimentalGunship", "experimentalGunshipLanded")

    fun supports(d: UnitDefinition): Boolean {
        val building = d.building ?: return false
        val production = d.production ?: return false
        val construction = d.construction ?: return false
        val maxHp = d.maximumHealth ?: return false
        return d.movement.type == MovementType.NONE &&
            d.techLevel in 1..3 &&
            d.radius.isFinite() && d.radius > 0.0 &&
            d.displayRadius.isFinite() && d.displayRadius > 0.0 &&
            d.totalFrames > 0 && d.imageScale.isFinite() && d.imageScale > 0.0 &&
            d.fogOfWarSightRange >= 0 &&
            maxHp.isFinite() && maxHp > 0.0 &&
            d.durability?.maxDamagePerHit == null &&
            construction.price >= 0L && construction.rate.isFinite() && construction.rate > 0f &&
            (d.build == null || (d.build.price == construction.price && d.build.rate.isFinite() && d.build.rate > 0f)) &&
            production.exitProfile == FactoryExitProfile.NATIVE_EXPERIMENTAL &&
            production.unitTypeIds.isNotEmpty() &&
            production.unitTypeIds.distinct().size == production.unitTypeIds.size &&
            production.speedMultiplier.isFinite() && production.speedMultiplier > 0f &&
            production.unitTypeIds.none { it in EXCLUDED_MENU_UNITS } &&
            building.footprint.left <= 0 && building.footprint.top <= 0 &&
            building.footprint.right >= 0 && building.footprint.bottom >= 0 &&
            building.footprint.left <= building.footprint.right &&
            building.footprint.top <= building.footprint.bottom &&
            building.placementFootprint.left <= building.placementFootprint.right &&
            building.placementFootprint.top <= building.placementFootprint.bottom &&
            !building.requiresResourcePool &&
            d.combat == null && d.builder == null && d.income == null && d.pointDefense == null &&
            d.nuclearSilo == null && d.mech == null && d.rotor == null && d.submarine == null &&
            d.amphibiousJet == null && d.transport == null && d.attachmentLayout == null &&
            d.attachmentModule == null && d.fixedUnderwaterTarget == null
    }
}

/**
 * Shared content-layer capability predicates for native/custom fixed factories so
 * [ContentSetValidator], `FactoryExit`, and `UpgradeRules` evaluate identical invariants.
 */
internal object NativeFactoryRules {
    val FACTORY_EXIT_PROFILES: Set<FactoryExitProfile> = setOf(
        FactoryExitProfile.NATIVE_LAND,
        FactoryExitProfile.NATIVE_SEA,
        FactoryExitProfile.NATIVE_AIR,
        FactoryExitProfile.CUSTOM_MECH,
        FactoryExitProfile.NATIVE_EXPERIMENTAL,
    )

    fun supportsSeaFactory(definition: UnitDefinition): Boolean {
        val building = definition.building ?: return false
        if (definition.nativeIni) return definition.production?.exitProfile == FactoryExitProfile.NATIVE_SEA &&
            definition.movement.moveSpeed == 0.0 && definition.maximumHealth != null
        val t2 = definition.techLevel >= 2
        return definition.className != "AuthoredBuilding" &&
            definition.techLevel in 1..2 &&
            definition.production?.let {
                it.exitProfile == FactoryExitProfile.NATIVE_SEA &&
                    it.unitTypeIds.isNotEmpty() &&
                    it.unitTypeIds.distinct().size == it.unitTypeIds.size
            } == true &&
            (definition.build != null || (definition.className == "CustomUnitMetadata" && definition.construction != null)) &&
            definition.construction != null &&
            definition.radius.isFinite() && definition.radius > 0.0 && definition.maximumHealth != null &&
            definition.movement.type == MovementType.NONE &&
            definition.fogOfWarSightRange >= 0 && definition.combat == null && definition.mech == null &&
            definition.builder == null && definition.income == null && definition.pointDefense == null &&
            definition.rotor == null && definition.fixedUnderwaterTarget == null && definition.deathExplosion == null &&
            (!t2 || definition.upgrades == null) &&
            building.footprint.left <= 0 && building.footprint.right >= 0 &&
            building.footprint.top <= 0 && building.footprint.bottom >= 0
    }

    fun supportsAirFactory(definition: UnitDefinition): Boolean {
        val building = definition.building ?: return false
        val t2 = definition.techLevel >= 2
        return definition.className != "AuthoredBuilding" &&
            definition.techLevel in 1..2 &&
            definition.production?.let {
                it.exitProfile == FactoryExitProfile.NATIVE_AIR &&
                    it.unitTypeIds.isNotEmpty() &&
                    it.unitTypeIds.distinct().size == it.unitTypeIds.size
            } == true &&
            (definition.build != null || (definition.className == "CustomUnitMetadata" && definition.construction != null)) &&
            definition.construction != null &&
            definition.radius.isFinite() && definition.radius > 0.0 && definition.maximumHealth != null &&
            definition.movement.type == MovementType.NONE && definition.fogOfWarSightRange >= 0 &&
            definition.combat == null && definition.mech == null && definition.builder == null && definition.income == null &&
            definition.pointDefense == null &&
            (!t2 || definition.upgrades == null) &&
            definition.deathExplosion == null && definition.rotor == null &&
            building.footprint.left <= 0 && building.footprint.right >= 0 &&
            building.footprint.top <= 0 && building.footprint.bottom >= 0
    }

    fun supportsMechFactory(definition: UnitDefinition): Boolean {
        val building = definition.building ?: return false
        val t2 = definition.techLevel >= 2
        val coreV2Building = definition.className == "CustomUnitMetadata" && definition.construction != null
        return definition.className != "AuthoredBuilding" &&
            definition.techLevel in 1..2 &&
            definition.production?.let {
                it.exitProfile == FactoryExitProfile.CUSTOM_MECH &&
                    it.unitTypeIds.isNotEmpty() &&
                    it.unitTypeIds.distinct().size == it.unitTypeIds.size
            } == true &&
            (definition.build != null || coreV2Building) &&
            definition.construction != null &&
            definition.radius.isFinite() && definition.radius > 0.0 && definition.maximumHealth != null &&
            definition.movement.type == MovementType.NONE && definition.fogOfWarSightRange >= 0 &&
            definition.combat == null && definition.mech == null && definition.builder == null && definition.income == null &&
            definition.pointDefense == null &&
            (!t2 || definition.upgrades == null) &&
            definition.deathExplosion == null && definition.rotor == null &&
            (definition.directHitTargetKind == DirectHitTargetKind.ORDINARY ||
                (coreV2Building && definition.directHitTargetKind == DirectHitTargetKind.NATIVE_BUILDING)) &&
            definition.durability?.maxDamagePerHit == null &&
            building.footprint.left <= 0 && building.footprint.right >= 0 &&
            building.footprint.top <= 0 && building.footprint.bottom >= 0 &&
            building.placementFootprint.left <= building.placementFootprint.right &&
            building.placementFootprint.top <= building.placementFootprint.bottom &&
            !building.requiresResourcePool
    }

    fun supportsByExitProfile(exitProfile: FactoryExitProfile, definition: UnitDefinition): Boolean = when (exitProfile) {
        FactoryExitProfile.NATIVE_LAND ->
            definition.className != "AuthoredBuilding" && definition.production?.exitProfile == FactoryExitProfile.NATIVE_LAND
        FactoryExitProfile.NATIVE_SEA -> supportsSeaFactory(definition)
        FactoryExitProfile.NATIVE_AIR -> supportsAirFactory(definition)
        FactoryExitProfile.CUSTOM_MECH -> supportsMechFactory(definition)
        FactoryExitProfile.NATIVE_EXPERIMENTAL -> ExperimentalFactoryRules.supports(definition)
        else -> false
    }
}

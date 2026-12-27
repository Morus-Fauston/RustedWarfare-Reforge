package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

/** Copy only the affected factory during composition. The checked input pack remains reusable. */
internal fun UnitDefinition.addReverseBuild(option: BuildOption): UnitDefinition {
    val factory = !option.nano && (production != null || building != null && builder == null)
    val nextProduction = if (!factory) production else {
        val base = production ?: ProductionProfile(emptyList())
        ProductionProfile((base.unitTypeIds + option.id).distinct(), base.exitProfile, base.speedMultiplier, base.rallyEnabled)
    }
    val nextBuilder = if (factory) builder else {
        val base = builder ?: BuilderProfile(emptyList())
        BuilderProfile((base.buildingTypeIds + option.id).distinct(), base.range, base.preparation, base.decay,
            base.repairRate, base.buildSpeedMultiplier, base.mainNanoTurret,
            if (option.nano) base.nanoConstructionTypes + option.id else base.nanoConstructionTypes,
            base.independentNanoTurnSpeed, base.buildingRangeBonus)
    }
    return UnitDefinition(
        id = id,
        className = className,
        radius = radius,
        displayRadius = displayRadius,
        totalFrames = totalFrames,
        imagePath = imagePath,
        imageScale = imageScale,
        movement = movement,
        retainedUnconsumed = retainedUnconsumed,
        fogOfWarSightRange = fogOfWarSightRange,
        combat = combat,
        durability = durability,
        building = building,
        production = nextProduction,
        build = build,
        directHitTargetKind = directHitTargetKind,
        pointDefense = pointDefense,
        upgrades = upgrades,
        income = income,
        builder = nextBuilder,
        construction = construction,
        deathExplosion = deathExplosion,
        mech = mech,
        rotor = rotor,
        fixedUnderwaterTarget = fixedUnderwaterTarget,
        authoredWaterCombat = authoredWaterCombat,
        shadowImagePath = shadowImagePath,
        shield = shield,
        shieldImagePath = shieldImagePath,
        submarine = submarine,
        amphibiousJet = amphibiousJet,
        transport = transport,
        transportSlots = transportSlots,
        transportSettings = transportSettings,
        energy = energy,
        customActions = customActions,
        afterburnTrailImagePath = afterburnTrailImagePath,
        groundHeight = groundHeight,
        maintenance = maintenance,
        reclaimPrice = reclaimPrice,
        selfRegenRate = selfRegenRate,
        techLevel = techLevel,
        nuclearSilo = nuclearSilo,
        attachmentLayout = attachmentLayout,
        attachmentModule = attachmentModule,
        afterburn = afterburn,
        blink = blink,
        attackMovement = attackMovement,
        initialWeaponFlagZero = initialWeaponFlagZero,
        authoredAirCombat = authoredAirCombat,
        authoredMaintenance = authoredMaintenance,
        movementCollision = movementCollision,
        mass = mass,
        explicitMovementCollision = explicitMovementCollision,
        overrideAndReplace = overrideAndReplace,
        aiHints = aiHints,
        deathSound = deathSound,
        displayText = displayText,
        displayTextZh = displayTextZh,
        displayDescription = displayDescription,
        displayDescriptionZh = displayDescriptionZh,
        isPickableStartingUnit = isPickableStartingUnit,
        startFalling = startFalling,
        isBio = isBio,
        showRangeUIGuide = showRangeUIGuide,
        arm1ImagePath = arm1ImagePath,
        arm2ImagePath = arm2ImagePath,
        arms = arms,
        projectileTable = projectileTable,
        placementRules = placementRules,
        buildOptions = buildOptions + (option.id to option),
        visuals = visuals,
        modActions = modActions,
        customSchema = CustomUnitSchema(customSchema.local, customSchema.global, customSchema.memory, customSchema.tags + initialActionTags),
        imageOffsetY = imageOffsetY,
    )
}

internal fun ReverseBuild.applyTo(units: MutableMap<String, UnitDefinition>, aliases: Map<String, String>) {
    val id = CoreModCatalog.resolveUnitId(owner, units, aliases)
        ?: reject(ContentErrorCode.BAD_REFERENCE, source, "core", "builtFrom", owner, "Unknown builder")
    val builder = units.getValue(id)
    if (product in builder.buildOptions) reject(ContentErrorCode.IDENTITY_CONFLICT, source, "core", "builtFrom", owner,
        "Duplicate build option")
    val label = "canBuild_reverse"
    val data = UnitSourceReader.EffectiveSections(linkedMapOf(label to fields.toMutableMap().apply { put("name", product) }),
        linkedMapOf(), false, true)
    val option = CanBuildSectionReader.read(CoreUnitSectionReader(source, data, {}), builder.customSchema, native = true)
    units[id] = builder.addReverseBuild(option.getValue(product))
}

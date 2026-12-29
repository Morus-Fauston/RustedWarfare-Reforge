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
    return withProductionOptions(nextProduction, nextBuilder, buildOptions + (option.id to option))
}

internal fun UnitDefinition.withGlobalLabels(labels: Map<String,CustomResourceDefinition>) =
    withProductionOptions(production, builder, buildOptions, labels)

private fun UnitDefinition.withProductionOptions(nextProduction: ProductionProfile?, nextBuilder: BuilderProfile?,
    options: Map<String,BuildOption>, labels: Map<String,CustomResourceDefinition> = customSchema.global): UnitDefinition {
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
        buildOptions = options,
        visuals = visuals,
        modActions = modActions,
        customSchema = CustomUnitSchema(customSchema.local, labels, customSchema.memory, customSchema.tags + initialActionTags),
        imageOffsetY = imageOffsetY,
        nativeIni = nativeIni,
        resourcePrice = resourcePrice,
        streamPrice = streamPrice,
    )
}

/** Resolve product prices against the final winners, including direct production and construction lists. */
internal fun UnitDefinition.inheritCosts(units: Map<String, UnitDefinition>): UnitDefinition {
    val options = linkedMapOf<String,BuildOption>()
    val products = production?.unitTypeIds.orEmpty()
    val construction = builder?.buildingTypeIds.orEmpty()
    for (target in products + construction + buildOptions.keys) {
        val cost = units[target]?.resourcePrice.orEmpty()
        val base = buildOptions[target]
        if (base?.price != null || cost.isEmpty()) continue
        options[target] = if (base == null) BuildOption(target,0.0,null,target in construction,cost,null,null,"Locked")
            else BuildOption(target,base.pos,base.tech,base.nano,cost,base.visible,base.locked,base.message,base.messageZh,base.reward,base.alternatives)
    }
    return if (options.isEmpty()) this else withProductionOptions(production,builder,buildOptions + options)
}

internal fun ReverseBuild.applyTo(units: MutableMap<String, UnitDefinition>, aliases: Map<String, String>,
    session: ContentPackReadSession) {
    val id = CoreModCatalog.resolveUnitId(owner, units, aliases)
    if (id == null) {
        session.degrade(source,section,"name",line,
            "Missing external producer $owner for $product. Only this reverse build link is inactive.")
        return
    }
    val builder = units.getValue(id)
    val label = "canBuild_reverse"
    val data = UnitSourceReader.EffectiveSections(linkedMapOf(label to fields.toMutableMap().apply { put("name", product) }),
        linkedMapOf(), false, true)
    session.effective[source] = data
    session.currentDeclaration = source
    val option = ContentPackReadSession.withSession(session) {
        CanBuildSectionReader.read(CoreUnitSectionReader(source, data, {}), builder.customSchema, native = true)
    }
    if (product in builder.buildOptions) {
        session.degrade(source,"core","builtFrom",1,"An explicit option already provides $product at $owner")
        return
    }
    val base = option.getValue(product)
    val cost = units.getValue(product).resourcePrice
    val effective = if (base.price != null || cost.isEmpty()) base else
        BuildOption(product, base.pos, base.tech, base.nano, cost, base.visible, base.locked, base.message, base.messageZh, base.reward, base.alternatives)
    units[id] = builder.addReverseBuild(effective)
}

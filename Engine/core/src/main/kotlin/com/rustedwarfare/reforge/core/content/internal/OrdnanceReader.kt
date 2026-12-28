package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

internal object OrdnanceReader {
    val attack = setOf("isFixedFiring", "isMelee", "meleeEngangementDistance", "meleeEngagementDistance",
        "aimOffsetSpread", "disablePassiveTargeting", "dieOnAttack", "stopTargetingAfterFiring",
        "clearTurretTargetAfterFiring", "canOnlyAttackUnitsWithTags", "canOnlyAttackUnitsWithoutTags")
    val weapon = attack + setOf("altProjectile", "altProjectileCondition", "onShoot_triggerActions",
        "onShoot_freezeBodyMovementFor", "unloadUpToXUnitsAndGiveAttackOrder")
    val mutator = Regex("mutator[^_]+_(ifUnitWithTags|ifUnitWithoutTags|directDamageMultiplier|areaDamageMultiplier|" +
        "changedExplodeEffect|addResourcesDirectHit|addResourcesAreaHit)")
    val projectile = setOf("unloadUpToXUnitsFromSource", "convertHitToSourceTeam",
        "explodeOnEndOfLife", "areaDamageNoFalloff", "areaRadiusFromEdge",
        "areaHitAirAndLandAtSameTime", "areaHitUnderwaterAlways", "spawnProjectilesOnCreate",
        "autoTargetingOnDeadTargetRange", "autoTargetingOnDeadTargetLead", "retargetingInFlight",
        "retargetingInFlightSearchRange", "retargetingInFlightSearchDelay", "retargetingInFlightSearchLead",
        "retargetingInFlightSearchOnlyTags", "pushForce", "pushVelocity", "moveWithParent", "sweepSpeed",
        "sweepOffset", "sweepOffsetFromTargetRadius", "nukeWeapon")

    fun placement(reader: CoreUnitSectionReader): List<PlacementRuleDefinition> {
        val sections = reader.sections.keys.filter { it.startsWith("placementRule_") }
        return CanBuildSectionReader.rules(reader).mapIndexed { i, rule ->
            rule.copy(eachTile = reader.optionalBoolean(sections[i], "checkEachTile", false),
                buildings = reader.optionalBoolean(sections[i], "excludeNonBuildings", false))
        }
    }

    private fun tags(value: String?) = value?.lowercase()?.split(',')?.map(String::trim)?.filter(String::isNotEmpty)?.toSet().orEmpty()

    fun condition(reader: CoreUnitSectionReader, section: String, key: String): LogicNode? =
        reader.sections[section]?.get(key)?.let { raw ->
            try {
                LogicBooleanParser(raw, reader.symbols, reader.symbols.global.keys).parse().also {
                    require(it.type == LogicType.BOOLEAN)
                }
            } catch (e: IllegalArgumentException) {
                reader.invalid(ContentErrorCode.BAD_REFERENCE, section, key, raw, e.message ?: "Expected condition")
            }
        }

    fun firing(reader: CoreUnitSectionReader, section: String): FireRules? {
        val row = reader.sections.getValue(section)
        val base = reader.sections["attack"].orEmpty()
        if (row.keys.none { it in weapon } && base.keys.none { it in attack }) return null
        fun source(key: String) = if (key in row) section else "attack"
        fun flag(key: String) = reader.optionalBoolean(source(key), key, false)
        fun number(key: String) = reader.number(source(key), key, 0.0)
        fun targets(key: String) = tags(row[key] ?: base[key])
        val alt = row["altProjectile"]
        val whenAlt = condition(reader, section, "altProjectileCondition")
        if ((alt == null) != (whenAlt == null) || alt != null && "projectile_$alt" !in reader.sections)
            reader.invalid(ContentErrorCode.BAD_REFERENCE, section, "altProjectile", alt, "Expected alternate round and condition")
        val actions = row["onShoot_triggerActions"]?.split(',')?.map(String::trim).orEmpty()
        for (action in actions) if (action !in reader.triggers)
            reader.invalid(ContentErrorCode.BAD_REFERENCE, section, "onShoot_triggerActions", action, "Unknown action")
        val reach = if ("meleeEngagementDistance" in row || "meleeEngagementDistance" in base)
            number("meleeEngagementDistance") else number("meleeEngangementDistance")
        return FireRules(flag("isFixedFiring"), flag("isMelee"), reach, number("aimOffsetSpread"),
            !flag("disablePassiveTargeting"), flag("dieOnAttack"), flag("stopTargetingAfterFiring"),
            flag("clearTurretTargetAfterFiring"), targets("canOnlyAttackUnitsWithTags"),
            targets("canOnlyAttackUnitsWithoutTags"), alt, whenAlt, actions,
            reader.parseTimeTicks(section, "onShoot_freezeBodyMovementFor", 0.0),
            reader.integer(section, "unloadUpToXUnitsAndGiveAttackOrder", 0))
    }

    fun flight(reader: CoreUnitSectionReader, section: String, create: List<SplitShot>): FlightRules {
        val row = reader.sections.getValue(section)
        fun flag(key: String) = reader.optionalBoolean(section, key, false)
        fun number(key: String, default: Double = 0.0) = reader.number(section, key, default)
        val groups = row.keys.filter(mutator::matches).map { it.substringBefore('_') }.distinct()
        val effects = groups.map { id ->
            val include = tags(row["${id}_ifUnitWithTags"])
            val exclude = tags(row["${id}_ifUnitWithoutTags"])
            if (include.isEmpty() && exclude.isEmpty())
                reader.invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, section, id, reason = "Missing target tag condition")
            ProjectileMutatorDefinition(include, exclude, number("${id}_directDamageMultiplier", 1.0),
                number("${id}_areaDamageMultiplier", 1.0), resources(reader, section, "${id}_addResourcesDirectHit"),
                resources(reader, section, "${id}_addResourcesAreaHit"), row["${id}_changedExplodeEffect"])
        }
        return FlightRules(create, effects, flag("explodeOnEndOfLife"), flag("areaDamageNoFalloff"),
            flag("areaRadiusFromEdge"), flag("areaHitAirAndLandAtSameTime"), flag("areaHitUnderwaterAlways"),
            reader.number(section, "pushForce", 0.0, signed = true), reader.number(section, "pushVelocity", 0.0, signed = true),
            flag("moveWithParent"), number("sweepSpeed", 1.0).toFloat(), number("sweepOffset").toFloat(),
            number("sweepOffsetFromTargetRadius", .4).toFloat(), flag("nukeWeapon"), flag("retargetingInFlight"),
            number("retargetingInFlightSearchRange", 120.0), number("retargetingInFlightSearchLead", 15.0),
            number("retargetingInFlightSearchDelay", 5.0), tags(row["retargetingInFlightSearchOnlyTags"]),
            number("autoTargetingOnDeadTargetRange", 120.0), number("autoTargetingOnDeadTargetLead", 15.0))
    }

    private fun resources(reader: CoreUnitSectionReader, section: String, key: String): Map<String, Double> {
        val result = linkedMapOf<String, Double>()
        val raw = reader.sections.getValue(section)[key] ?: return result
        for (entry in raw.split(',')) {
            val pair = entry.split(':', '=').map(String::trim)
            val id = if (pair.size == 1) "credits" else pair.first()
            val amount = pair.last().toDoubleOrNull()
            if (id !in standardResources && id !in reader.symbols.global && id !in reader.symbols.local ||
                pair.size > 2 || amount == null || !amount.isFinite() || id in result ||
                id == "credits" && amount.toLong().toDouble() != amount)
                reader.invalid(ContentErrorCode.BAD_REFERENCE, section, key, entry, "Invalid impact resource")
            result[id] = amount
        }
        return result
    }
}

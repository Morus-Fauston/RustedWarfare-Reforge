package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

internal object OrdnanceReader {
    val attack = setOf("isFixedFiring", "isMelee", "meleeEngangementDistance", "meleeEngagementDistance",
        "aimOffsetSpread", "disablePassiveTargeting", "dieOnAttack", "stopTargetingAfterFiring",
        "clearTurretTargetAfterFiring", "canOnlyAttackUnitsWithTags", "canOnlyAttackUnitsWithoutTags")
    val weapon = attack + setOf("height", "barrelHeight", "idleSweepAddRandomAngle", "altProjectile", "altProjectileCondition", "onShoot_triggerActions",
        "onShoot_freezeBodyMovementFor", "unloadUpToXUnitsAndGiveAttackOrder")
    val mutator = Regex("mutator[^_]+_(ifUnitWithTags|ifUnitWithoutTags|directDamageMultiplier|areaDamageMultiplier|" +
        "changedExplodeEffect|addResourcesDirectHit|addResourcesAreaHit)")
    val projectile = setOf("interceptProjectile_removeTargetLifeOnly","friendlyFire", "alwaysVisibleInFog", "disableLeadTargeting", "leadTargetingSpeedCalculation",
        "targetGround_includeTargetHeight", "targetGroundHeightOffset", "initialUnguidedSpeedX", "initialUnguidedSpeedY",
        "delayedStartTimer", "instantReuseLast_alsoChangeTurretAim", "instantReuseLast_keepAreaDamageList",
        "hullDamageMultiplier", "areaIgnoreUnitsCloserThan", "unloadUpToXUnitsFromSource", "convertHitToSourceTeam",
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

    private val categories = listOf("canAttackLandUnits","canAttackFlyingUnits","canAttackUnderwaterUnits")
    private fun dynamic(value: String?) = value != null && value.lowercase() !in setOf(
        "1","0","true","false","not_flying","if not self.flying","not self.flying")

    fun category(reader: CoreUnitSectionReader, section: String, key: String, default: Boolean): Boolean {
        if (reader.native && dynamic(reader.sections[section]?.get(key))) {
            condition(reader,section,key)
            return true
        }
        return reader.optionalBoolean(section,key,default)
    }

    fun firing(reader: CoreUnitSectionReader, section: String, gate: LogicNode?): FireRules? {
        val row = reader.sections.getValue(section)
        val base = reader.sections["attack"].orEmpty()
        fun source(key: String) = if (key in row) section else "attack"
        fun predicate(key: String): LogicNode? = if (reader.native && dynamic(row[key] ?: base[key]))
            condition(reader,source(key),key) else null
        val checks = categories.map(::predicate)
        val cost = if (reader.native) resources(reader,section,"resourceUsage") else emptyMap()
        if (cost.isEmpty() && gate == null && checks.all { it == null } && row.keys.none { it in weapon } && base.keys.none { it in attack }) return null
        fun flag(key: String) = reader.optionalBoolean(source(key), key, false)
        fun number(key: String) = reader.number(source(key), key, 0.0)
        fun targets(key: String) = tags(row[key] ?: base[key])
        val alt = row["altProjectile"]
        val whenAlt = condition(reader, section, "altProjectileCondition")
        if ((alt == null) != (whenAlt == null) || alt != null && "projectile_$alt" !in reader.sections)
            reader.invalid(ContentErrorCode.BAD_REFERENCE, section, "altProjectile", alt, "Expected alternate round and condition")
        val actions = row["onShoot_triggerActions"]?.split(',')?.map { part ->
            val name = part.trim()
            if (!reader.native || name in reader.triggers) name else reader.triggers.singleOrNull { it.equals(name,true) } ?: name
        }.orEmpty()
        for (action in actions) if (action !in reader.triggers)
            reader.invalid(ContentErrorCode.BAD_REFERENCE, section, "onShoot_triggerActions", action, "Unknown action")
        val reach = if ("meleeEngagementDistance" in row || "meleeEngagementDistance" in base)
            number("meleeEngagementDistance") else number("meleeEngangementDistance")
        return FireRules(flag("isFixedFiring"), flag("isMelee"), reach, number("aimOffsetSpread"),
            !flag("disablePassiveTargeting"), flag("dieOnAttack"), flag("stopTargetingAfterFiring"),
            flag("clearTurretTargetAfterFiring"), targets("canOnlyAttackUnitsWithTags"),
            targets("canOnlyAttackUnitsWithoutTags"), alt, whenAlt, actions,
            reader.parseTimeTicks(section, "onShoot_freezeBodyMovementFor", 0.0),
            reader.integer(section, "unloadUpToXUnitsAndGiveAttackOrder", 0),
            reader.number(section, "height", 0.0, signed = true), reader.number(section, "barrelHeight", 0.0, signed = true),
            cost, gate, checks[0], checks[1], checks[2])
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
            if (reader.native && reader.sections[section]?.get("pushForce") == "Infinity") {
                reader.visualFallback(section,"pushForce","Unlimited impulse stops at the map or collision boundary")
                Double.MAX_VALUE
            } else reader.number(section, "pushForce", 0.0, signed = true),
            if (reader.native && reader.sections[section]?.get("pushVelocity") == "Infinity") {
                reader.visualFallback(section,"pushVelocity","Unlimited velocity stops at the map or collision boundary")
                Double.MAX_VALUE
            } else reader.number(section, "pushVelocity", 0.0, signed = true),
            flag("moveWithParent"), number("sweepSpeed", 1.0).toFloat(), reader.number(section,"sweepOffset",0.0,signed=reader.native).toFloat().also { value ->
                if (!value.isFinite()) reader.invalid(ContentErrorCode.MALFORMED_SYNTAX,section,"sweepOffset",reason="Non-finite sweep offset")
            },
            number("sweepOffsetFromTargetRadius", .4).toFloat(), flag("nukeWeapon"), flag("retargetingInFlight"),
            number("retargetingInFlightSearchRange", 120.0), number("retargetingInFlightSearchLead", 15.0),
            number("retargetingInFlightSearchDelay", 5.0), tags(row["retargetingInFlightSearchOnlyTags"]),
            number("autoTargetingOnDeadTargetRange", 120.0), number("autoTargetingOnDeadTargetLead", 15.0),
            course(reader, section))
    }

    private fun course(reader: CoreUnitSectionReader, section: String): ProjectileCourse {
        fun flag(key: String) = reader.optionalBoolean(section, key, false)
        fun signed(key: String) = reader.number(section, key, 0.0, signed = true)
        val row = reader.sections.getValue(section)
        val audience = when {
            row["friendlyFire"].equals("only-ignoreEnemy", true) -> FireAudience.ALLIES
            flag("friendlyFire") -> FireAudience.ALL
            else -> FireAudience.ENEMIES
        }
        val delay = row["delayedStartTimer"]?.let {
            if (it.removeSuffix("s").toDoubleOrNull() == 0.0) 0.0 else reader.parseTimeTicks(section, "delayedStartTimer")
        } ?: 0.0
        return ProjectileCourse(audience, flag("alwaysVisibleInFog"), flag("disableLeadTargeting"),
            row["leadTargetingSpeedCalculation"]?.let { signed("leadTargetingSpeedCalculation").takeIf { it > 0 } },
            flag("targetGround_includeTargetHeight"), signed("targetGroundHeightOffset"),
            signed("initialUnguidedSpeedX"), signed("initialUnguidedSpeedY"), delay,
            flag("instantReuseLast_alsoChangeTurretAim"), flag("instantReuseLast_keepAreaDamageList"),
            reader.number(section, "hullDamageMultiplier", 1.0), reader.number(section, "areaIgnoreUnitsCloserThan", 0.0),
            flag("interceptProjectile_removeTargetLifeOnly"))
    }

    private fun resources(reader: CoreUnitSectionReader, section: String, key: String): Map<String, Double> {
        val result = linkedMapOf<String, Double>()
        val raw = reader.sections.getValue(section)[key] ?: return result
        for (entry in raw.split(',')) {
            val pair = entry.split(':', '=').map(String::trim)
            val id = if (pair.size == 1) "credits" else pair.first()
            val flag = key == "resourceUsage" && id in setOf("hasFlag","hasMissingFlag","setFlag","unsetFlag") ||
                reader.native && id in setOf("setFlag","unsetFlag")
            if (reader.native && key == "resourceUsage" && id in setOf("setFlag","unsetFlag") &&
                pair.size == 2 && '-' in pair.last()) {
                val range = pair.last().split('-',limit=2).map { it.toIntOrNull() ?: -1 }
                if (range[0] !in 0..31 || range[1] !in range[0]..31 || "@$id" in result)
                    reader.invalid(ContentErrorCode.BAD_REFERENCE,section,key,entry,"Invalid flag range")
                result["@$id"] = (range[0]..range[1]).fold(0) { mask, bit -> mask or (1 shl bit) }.toDouble()
                continue
            }
            val amount = when {
                reader.native && key != "resourceUsage" && id == "hp" && pair.last() == "-Infinity" -> {
                    reader.visualFallback(section,key,"Explicit negative Infinity drains hit points with bounded damage")
                    -1e12
                }
                else -> pair.last().toDoubleOrNull()
            }
            if (flag && pair.last().toIntOrNull() !in 0..31 ||
                !flag && id !in standardResources && id !in reader.symbols.global && id !in reader.symbols.local ||
                pair.size > 2 || amount == null || !amount.isFinite() || id in result ||
                id == "credits" && amount.toLong().toDouble() != amount)
                reader.invalid(ContentErrorCode.BAD_REFERENCE, section, key, entry, "Invalid impact resource")
            result[id] = amount
        }
        return result
    }
}

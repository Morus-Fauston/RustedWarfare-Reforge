package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

internal object ModCombatReader {
    fun aliased(reader: CoreUnitSectionReader, section: String, key: String, fallback: Double): Double {
        val fields = reader.sections.getValue(section)
        val other = key.replace("armour", "armor")
        if (key in fields && other in fields)
            reader.invalid(ContentErrorCode.IDENTITY_CONFLICT, section, key, reason = "Duplicate armour declaration")
        return reader.number(section, if (key in fields) key else other, fallback, signed = reader.native && key == "armourIgnoreAmount")
    }

    fun armour(reader: CoreUnitSectionReader): ArmorProfile? {
        if (reader.sections.getValue("core").keys.none { it.startsWith("armor") || it.startsWith("armour") }) return null
        return ArmorProfile(aliased(reader, "core", "armour", 0.0), aliased(reader, "core", "armourMinDamageToKeep", 1.0))
    }

    fun impact(reader: CoreUnitSectionReader, section: String, payload: Boolean): ImpactEffects? {
        val row = reader.sections.getValue(section)
        val native = ContentPackReadSession.current()?.nativeMod == true
        val expiry = row["spawnProjectilesOnEndOfLife"]
        val extended = native && ("spawnUnit" in row ||
            listOf("areaDamage","directDamage","targetSpeed","targetSpeedAcceleration","speed").any { (row[it]?.toDoubleOrNull() ?: 0.0) < 0 } ||
            "speedSpread" in row) || row.keys.any { it in OrdnanceReader.projectile || OrdnanceReader.mutator.matches(it) }
        if (payload && extended) reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, section, "spawnUnit", reason = "Payload cannot carry impact modifiers")
        if (payload || !extended && row.keys.none { it in setOf("tags", "spawnProjectilesOnHit", "spawnProjectilesOnExplode",
                "teleportSource", "shouldRevealFog") } && (expiry == null || !native && '*' !in expiry && ',' !in expiry)) return null
        fun children(key: String): List<SplitShot> {
            val value = row[key]?.takeUnless { it.equals("NONE",true) || native && it.isBlank() } ?: return emptyList()
            var total = 0
            return try {
                ModActionContentReader.split(value).map { item ->
                    val (token,params) = ModActionContentReader.descriptor(item) { option, previous ->
                        require(native && option.lowercase() in setOf("offsetrandomx","offsetrandomy","offsetrandomdir") &&
                            kotlin.math.abs(previous.toDouble()) <= 1e9)
                        reader.visualFallback(section,key,"Repeated $option uses the last offset")
                    }
                    val id = token.substringBefore('*').trim()
                    val count = token.substringAfter('*',"1").trim().toInt()
                    val maximum = if (native) 256 else 32
                    require(count in 1..maximum && total + count <= maximum) { "Split count outside 1..$maximum" }
                    total += count
                    val name = if ("projectile_$id" in reader.sections) id else
                        reader.sections.keys.singleOrNull { native && it.equals("projectile_$id",true) }?.substringAfter('_')
                            ?: throw IllegalArgumentException("Unknown child $id")
                    child(name,count,params).also {
                        if (it.limit > 10000) require(native && !returnsTo(reader,section,name)) {
                            "Excessive recursion on a cyclic projectile path"
                        }
                    }
                }
            } catch (bad: IllegalArgumentException) {
                reader.invalid(ContentErrorCode.BAD_REFERENCE,section,key,value,bad.message ?: "Invalid split")
            }
        }
        val spawns = row["spawnUnit"]?.takeIf { native && it.isNotBlank() }?.let { raw ->
            try { ImpactSpawns(ModActionContentReader.payload(raw,reader.symbols)) }
            catch (bad: IllegalArgumentException) {
                reader.invalid(ContentErrorCode.BAD_REFERENCE,section,"spawnUnit",raw,bad.message ?: "Invalid payload")
            }
        }
        return ImpactEffects(reader.required("core", "name"), section.removePrefix("projectile_"),
            row["tags"]?.split(',')?.map { it.trim().lowercase() }?.toSet().orEmpty(),
            children("spawnProjectilesOnHit"), children("spawnProjectilesOnExplode"), children("spawnProjectilesOnEndOfLife"),
            reader.optionalBoolean(section, "teleportSource", false), reader.optionalBoolean(section, "shouldRevealFog", false),
            OrdnanceReader.flight(reader, section, children("spawnProjectilesOnCreate")),
            reader.integer(section, "unloadUpToXUnitsFromSource", 0).also {
                if (it !in 0..1000) reader.invalid(ContentErrorCode.BAD_REFERENCE, section,
                    "unloadUpToXUnitsFromSource", reason = "Expected a cargo count in 0..1000")
            }, reader.optionalBoolean(section, "convertHitToSourceTeam", false),spawns)
    }

    private fun returnsTo(reader: CoreUnitSectionReader, origin: String, child: String): Boolean {
        val graph = reader.sections.filterKeys { it.startsWith("projectile_") }
            .entries.groupBy { it.key.substringAfter('_').lowercase() }
        val pending = ArrayDeque<String>()
        val seen = mutableSetOf<String>()
        pending.add(child.lowercase())
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!seen.add(id)) continue
            if (origin.equals("projectile_$id",true)) return true
            for (row in graph[id].orEmpty()) for ((field, raw) in row.value) {
                if (!field.startsWith("spawnProjectilesOn")) continue
                for (part in raw.split(',')) pending.add(part.substringBefore('(').substringBefore('*').trim().lowercase())
            }
        }
        return false
    }

    private fun child(name: String, count: Int, params: Map<String,String>): SplitShot {
        val args = params.mapKeys { it.key.lowercase() }.toMutableMap()
        require(args.size == params.size)
        fun number(key: String, default: Double = 0.0) =
            args.remove(key)?.toDouble()?.also { require(it.isFinite() && kotlin.math.abs(it) <= 1e9) } ?: default
        val random = number("offsetrandomxy")
        val limit = args.remove("recursionlimit")?.toInt() ?: 4
        val chance = number("spawnchance",1.0)
        val maximum = args.remove("maxspawnlimit")?.toInt() ?: Int.MAX_VALUE
        require(limit >= 0 && chance in 0.0..1.0 && maximum >= 0)
        val result = SplitShot(name,count,limit,chance,number("offsetx"),number("offsety"),
            number("xoffsetrelative"),number("yoffsetrelative"),number("offsetheight"),number("offsetdir"),
            number("offsetrandomx",random),number("offsetrandomy",random),number("offsetrandomdir"),maximum)
        require(args.isEmpty()) { "Unknown child option ${args.keys.first()}" }
        return result
    }

    fun policy(reader: CoreUnitSectionReader, section: String): MountPolicy {
        fun flag(key: String, default: Boolean = false) = reader.optionalBoolean(section, key, default)
        val shield = flag("redirectDamageToParent_shieldOnly")
        return MountPolicy(flag("keepAliveWhenParentDies"), flag("canBeAttackedAndDamaged"),
            flag("redirectDamageToParent") || shield, shield, flag("lockDir", flag("lockRotation")), flag("rotateWithParent", true),
            flag("resetRotationWhenNotAttacking"), flag("prioritizeParentsMainTarget"), flag("addTransportedUnits"),
            flag("setDrawLayerOnBottom", flag("isDrawLayerOnBottom")), flag("setDrawLayerOnTop"),
            flag("lockLegMovement"), flag("deattachIfWantingToMove"), flag("createIncompleteIfParentIs"),
            reader.sections.getValue(section)["showAllActionsFrom"]?.also {
                OrdnanceReader.condition(reader, section, "showAllActionsFrom")
            }, flag("alwaysAllowedToAttackParentsMainTarget"), flag("onlyAttackParentsMainTarget"),
            flag("onParentTeamChangeKeepCurrentTeam"), flag("isUnselectable", true), flag("isUnselectableAsTarget"),
            flag("canAttack", true), section.substringAfter('_'), flag("isVisible",true) && !flag("hidden"),
            reader.number(section,"height",0.0,signed=true),flag("unloadInCurrentPosition"),flag("keepWaypointsNeedingMovement"))
    }
}

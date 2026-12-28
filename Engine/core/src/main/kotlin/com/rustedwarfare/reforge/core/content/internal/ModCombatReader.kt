package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

internal object ModCombatReader {
    fun aliased(reader: CoreUnitSectionReader, section: String, key: String, fallback: Double): Double {
        val fields = reader.sections.getValue(section)
        val other = key.replace("armour", "armor")
        if (key in fields && other in fields)
            reader.invalid(ContentErrorCode.IDENTITY_CONFLICT, section, key, reason = "Duplicate armour declaration")
        return reader.number(section, if (key in fields) key else other, fallback)
    }

    fun armour(reader: CoreUnitSectionReader): ArmorProfile? {
        if (reader.sections.getValue("core").keys.none { it.startsWith("armor") || it.startsWith("armour") }) return null
        return ArmorProfile(aliased(reader, "core", "armour", 0.0), aliased(reader, "core", "armourMinDamageToKeep", 1.0))
    }

    fun impact(reader: CoreUnitSectionReader, section: String, payload: Boolean): ImpactEffects? {
        val row = reader.sections.getValue(section)
        val native = ContentPackReadSession.current()?.nativeMod == true
        val expiry = row["spawnProjectilesOnEndOfLife"]
        val extended = row.keys.any { it in OrdnanceReader.projectile || OrdnanceReader.mutator.matches(it) }
        if (payload && extended) reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, section, "spawnUnit", reason = "Payload cannot carry impact modifiers")
        if (payload || !extended && row.keys.none { it in setOf("tags", "spawnProjectilesOnHit", "spawnProjectilesOnExplode",
                "teleportSource", "shouldRevealFog") } && (expiry == null || !native && '*' !in expiry && ',' !in expiry)) return null
        fun children(key: String): List<SplitShot> {
            val value = row[key]?.takeUnless { it.equals("NONE", true) } ?: return emptyList()
            var total = 0
            return value.split(',').map { item ->
                val id = item.substringBefore('*').trim()
                val count = item.substringAfter('*', "1").trim().toIntOrNull()
                if ("projectile_$id" !in reader.sections || count == null || count !in 1..32 || total + count > 32)
                    reader.invalid(ContentErrorCode.BAD_REFERENCE, section, key, item, "Unknown child or split count outside 1..32")
                total += count
                SplitShot(id, count)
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
            }, reader.optionalBoolean(section, "convertHitToSourceTeam", false))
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
            flag("canAttack", true), section.substringAfter('_'), flag("isVisible",true),
            reader.number(section,"height",0.0,signed=true),flag("unloadInCurrentPosition"))
    }
}

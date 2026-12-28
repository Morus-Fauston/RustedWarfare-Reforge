package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path

internal object TransportContent {
    fun cargo(reader: CoreUnitSectionReader): Map<String, List<SplitShot>> {
        val result = linkedMapOf<String, List<SplitShot>>()
        for ((section, row) in reader.loaded.values) {
            if (!section.startsWith("action_") && !section.startsWith("hiddenAction_")) continue
            val value = row.remove("addUnitsIntoTransport") ?: continue
            row.putIfAbsent("requireConditional", "true")
            result[section.substringAfter('_')] = value.split(',').map {
                val name = it.substringBefore('*').trim()
                val count = it.substringAfter('*', "1").trim().toIntOrNull()
                if (name.isEmpty() || count == null || count !in 1..1000)
                    reader.invalid(ContentErrorCode.BAD_REFERENCE, section, "addUnitsIntoTransport", it, "Invalid cargo")
                SplitShot(name, count)
            }
        }
        return result
    }

    fun native(reader: CoreUnitSectionReader, cargo: Map<String, List<SplitShot>>): TransportSettings? {
        if (ContentPackReadSession.current()?.nativeMod != true &&
            ("maxTransportingUnits" !in reader.sections["core"].orEmpty() || "transportProfile" in reader.sections["core"].orEmpty())) return null
        val core = reader.sections.getValue("core")
        val capacity = reader.integer("core", "maxTransportingUnits", 0)
        if (capacity == 0 && cargo.isEmpty()) {
            for (key in listOf("transportUnitsHealBy", "transportUnitsKeepWaypoints", "whileNeutralTransportAnyTeam",
            "whileNeutralConvertToTransportedTeam", "convertToNeutralIfNotTransporting", )) if (key in core)
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE,"core",key,core[key],"Missing transport capacity")
            for (key in listOf("transportUnitsBlockOtherTransports","transportUnitsOnTeamChangeKeepCurrentTeam")) {
                if (key !in core) continue
                reader.optionalBoolean("core",key,false)
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE,"core",key,core[key],"Missing transport capacity")
            }
            return null
        }
        if (capacity !in 1..1000) reader.invalid(ContentErrorCode.BAD_REFERENCE, "core",
            "maxTransportingUnits", reason = "Expected capacity in 1..1000")
        fun flag(key: String, default: Boolean) = reader.optionalBoolean("core", "transportUnits$key", default)
        val movements = core["transportUnitsRequireMovementType"]?.split(',')?.map { value ->
            MovementType.entries.singleOrNull { it.name.equals(value.trim(), true) && it != MovementType.NONE }
                ?: reader.invalid(ContentErrorCode.BAD_REFERENCE, "core", "transportUnitsRequireMovementType", value, "Unknown movement")
        }?.toSet().orEmpty()
        val tags = core["transportUnitsRequireTag"]?.lowercase()?.split(',')?.map(String::trim)?.toSet().orEmpty()
        val ticks = reader.parseTimeTicks("core", "transportUnitsUnloadDelayBetweenEachUnit", 30.0)
        val terrain = if (flag("CanUnloadUnits", true)) TransportUnloadTerrain.EITHER else TransportUnloadTerrain.NEVER
        return TransportSettings(capacity, movements.firstOrNull() ?: MovementType.LAND, terrain, StrictMath.ceil(ticks).toInt(),
            true, flag("AddUnloadOption", true), flag("EachUnitAlwaysUsesSingleSlot", false), flag("KillOnDeath", true),
            flag("BlockAirAndWaterUnits", true), movements, tags, cargo,
            flag("BlockOtherTransports",true), flag("OnTeamChangeKeepCurrentTeam",false),
            reader.number("core","transportUnitsHealBy",0.0), flag("KeepWaypoints",false),
            reader.optionalBoolean("core","whileNeutralTransportAnyTeam",false),
            reader.optionalBoolean("core","whileNeutralConvertToTransportedTeam",false),
            reader.optionalBoolean("core","convertToNeutralIfNotTransporting",false))
    }

    fun read(path: Path, loaded: UnitSourceReader.EffectiveSections): TransportSettings? {
        val declarations = loaded.values.entries.filter { (name, fields) ->
            name.startsWith("ability_") && fields["type"] == "transport"
        }
        if (declarations.isEmpty()) return null
        if (!loaded.structured || declarations.size != 1)
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, path, declarations.last().key, "type",
                reason = "Only one structured transport ability can own cargo")
        val (section, fields) = declarations.single()
        fun invalid(field: String): Nothing {
            val origin = loaded.origins[section to field] ?: loaded.origins[section to "type"]
            val error = ContentError(ContentErrorCode.MALFORMED_SYNTAX, path.toString(), section, field,
                fields[field], "Invalid transport ability parameter")
            throw ContentReadException(origin?.locate(error, "[$section].$field") ?: error)
        }
        val capacity = fields["capacity"]?.toIntOrNull()?.takeIf { it in 1..1000 } ?: invalid("capacity")
        val movement = MovementType.entries.singleOrNull { it.name == fields["passengerMovement"] && it != MovementType.NONE }
            ?: invalid("passengerMovement")
        val terrain = TransportUnloadTerrain.entries.singleOrNull { it.name.lowercase() == fields["unloadTerrain"] }
            ?: invalid("unloadTerrain")
        val ticks = fields["unloadTicks"]?.toIntOrNull()?.takeIf { it in 1..36000 } ?: invalid("unloadTicks")
        for (field in fields.keys - setOf("type", "capacity", "passengerMovement", "unloadTerrain", "unloadTicks")) invalid(field)
        return TransportSettings(capacity, movement, terrain, ticks)
    }
}

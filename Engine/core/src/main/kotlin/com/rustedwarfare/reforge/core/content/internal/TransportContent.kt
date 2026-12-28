package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path

internal object TransportContent {
    fun cargo(reader: CoreUnitSectionReader): Map<String, List<CargoLoad>> {
        val result = linkedMapOf<String, List<CargoLoad>>()
        for ((section, row) in reader.loaded.values) {
            if (!section.startsWith("action_") && !section.startsWith("hiddenAction_")) continue
            val value = row.remove("addUnitsIntoTransport") ?: continue
            row.putIfAbsent("requireConditional", "true")
            if (reader.native && (value.isBlank() || value.equals("NONE",true))) continue
            val entries = try {
                ModActionContentReader.split(value).mapNotNull { item ->
                    val (token, options) = ModActionContentReader.descriptor(item)
                    val name = token.substringBefore('*').trim()
                    val count = token.substringAfter('*', "1").trim().toInt()
                    require(name.isNotEmpty() && count in 0..1000)
                    var ammo = 0.0
                    val flags = if (options.isEmpty()) 0 else {
                        require(reader.native && options.keys == setOf("addResources"))
                        val pair = options.getValue("addResources").split('=',':').map(String::trim)
                        require(pair.size == 2)
                        if (pair[0] == "ammo") {
                            ammo = pair[1].toDouble()
                            require(ammo.isFinite() && ammo >= 0.0)
                            0
                        } else {
                            require(pair[0] == "setFlag")
                            val bit = pair[1].toInt()
                            require(bit in 0..31)
                            1 shl bit
                        }
                    }
                    if (reader.native && count == 0) return@mapNotNull null
                    require(count > 0)
                    CargoLoad(name,count,flags,ammo)
                }
            } catch (_: IllegalArgumentException) {
                reader.invalid(ContentErrorCode.BAD_REFERENCE, section, "addUnitsIntoTransport", value, "Invalid cargo")
            }
            if (entries.isNotEmpty()) result[section.substringAfter('_')] = entries
        }
        return result
    }

    fun native(reader: CoreUnitSectionReader, cargo: Map<String, List<CargoLoad>>): TransportSettings? {
        if (ContentPackReadSession.current()?.nativeMod != true &&
            ("maxTransportingUnits" !in reader.sections["core"].orEmpty() || "transportProfile" in reader.sections["core"].orEmpty())) return null
        val core = reader.sections.getValue("core")
        val capacity = reader.integer("core", "maxTransportingUnits", 0)
        if (capacity == 0 && cargo.isEmpty()) {
            if ("transportUnitsHealBy" in core) {
                reader.number("core","transportUnitsHealBy")
                if (!reader.native) reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE,"core","transportUnitsHealBy",reason="Missing transport capacity")
                reader.visualFallback("core","transportUnitsHealBy","No cargo can receive healing on a zero-capacity carrier")
            }
            for (key in listOf("transportUnitsKeepWaypoints", "whileNeutralTransportAnyTeam",
            "whileNeutralConvertToTransportedTeam", "convertToNeutralIfNotTransporting", )) if (key in core)
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE,"core",key,core[key],"Missing transport capacity")
            for (key in listOf("transportUnitsBlockOtherTransports","transportUnitsOnTeamChangeKeepCurrentTeam")) {
                if (key !in core) continue
                val enabled = reader.optionalBoolean("core",key,false)
                if (reader.native && key == "transportUnitsBlockOtherTransports" && !enabled) {
                    reader.visualFallback("core",key,"No cargo can board a zero-capacity carrier")
                    continue
                }
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE,"core",key,core[key],"Missing transport capacity")
            }
            return null
        }
        if (!reader.native && capacity !in 1..1000) reader.invalid(ContentErrorCode.BAD_REFERENCE, "core",
            "maxTransportingUnits", reason = "Expected capacity in 1..1000")
        fun flag(key: String, default: Boolean) = reader.optionalBoolean("core", "transportUnits$key", default)
        val movements = core["transportUnitsRequireMovementType"]?.split(',')?.map { value ->
            MovementType.entries.singleOrNull { it.name.equals(value.trim(), true) && it != MovementType.NONE }
                ?: reader.invalid(ContentErrorCode.BAD_REFERENCE, "core", "transportUnitsRequireMovementType", value, "Unknown movement")
        }?.toSet().orEmpty()
        val tags = core["transportUnitsRequireTag"]?.lowercase()?.split(',')?.map(String::trim)?.toSet().orEmpty()
        val ticks = reader.parseTimeTicks("core", "transportUnitsUnloadDelayBetweenEachUnit", 30.0)
        fun condition(key: String) = if (core[key]?.lowercase() in setOf(null,"1","0","true","false")) null
            else OrdnanceReader.condition(reader,"core",key)
        val unload = condition("transportUnitsCanUnloadUnits")
        val kill = condition("transportUnitsKillOnDeath")
        val terrain = if (unload != null || flag("CanUnloadUnits", true)) TransportUnloadTerrain.EITHER else TransportUnloadTerrain.NEVER
        return TransportSettings(capacity, movements.firstOrNull() ?: MovementType.LAND, terrain, StrictMath.ceil(ticks).toInt(),
            true, flag("AddUnloadOption", true), flag("EachUnitAlwaysUsesSingleSlot", false), kill != null || flag("KillOnDeath", true),
            flag("BlockAirAndWaterUnits", true), movements, tags, cargo,
            flag("BlockOtherTransports",true), flag("OnTeamChangeKeepCurrentTeam",false),
            reader.number("core","transportUnitsHealBy",0.0), flag("KeepWaypoints",false),
            reader.optionalBoolean("core","whileNeutralTransportAnyTeam",false),
            reader.optionalBoolean("core","whileNeutralConvertToTransportedTeam",false),
            reader.optionalBoolean("core","convertToNeutralIfNotTransporting",false),
            if (unload == null && kill == null) null else TransportConditions(unload,kill))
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

package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path

internal object CustomResourceReader {
    val fields = setOf("displayName", "displayNameShort", "displayColor", "displayRoundedDown", "displayWhenZero",
        "hidden", "priority", "displayPrefix", "displayPrefixWhenNegative", "iconImage", "initialValue", "minValue", "maxValue")
    private val identifier = Regex("""[\p{L}_][\p{L}_0-9]*""")
    private fun validName(name: String) = identifier.matches(name) ||
        ContentPackReadSession.current()?.nativeMod == true && name.matches(Regex("""[0-9]+[\p{L}_][\p{L}_0-9]*"""))
    fun symbol(key: String) = key.startsWith("@define ") && identifier.matches(key.removePrefix("@define ").trim())

    // Only pass expressions with a current authoritative consumer to the finite action reader.
    fun validateActionInputs(reader: CoreUnitSectionReader, schema: CustomUnitSchema) {
        for ((section, values) in reader.sections) {
            if (!section.startsWith("action_") && !section.startsWith("hiddenAction_")) continue
            for ((key, raw) in values) {
                val supported = when (key) {
                    "autoTrigger" -> raw in setOf("if self.completed", "if self.overWater()", "if not self.overWater()",
                        "OVER_WATER", "NOT_OVER_WATER", "ENERGY_EMPTY", "if self.energy(empty=true)", "true")
                    "isLocked" -> raw == "if not game.nukesEnabled()" && "fireTurretXAtGround" in values
                    "isActive" -> raw == "if self.isOverwater" ||
                        values["addResources"] == "ammo=1" && raw.matches(Regex("""if self[.]ammoIncludingQueued[(]lessThan=[0-9]+[)]"""))
                    "isVisible" -> raw == "true" || raw == "false"
                    "addResources" -> raw in setOf("ammo=1", "setFlag=1", "unsetFlag=1")
                    "resourceAmount" -> raw == "energy" || raw == "IGNORE"
                    else -> continue
                }
                if (supported) continue
                if (key !in setOf("addResources", "resourceAmount")) {
                    try {
                        LogicBoolean.compile(raw, schema)
                    } catch (bad: IllegalArgumentException) {
                        reader.invalid(ContentErrorCode.BAD_REFERENCE, section, key, raw, bad.message ?: "Invalid condition")
                    }
                }
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, section, key, raw, "No action consumer for this expression")
            }
        }
    }

    fun read(path: Path, loaded: UnitSourceReader.EffectiveSections): CustomUnitSchema {
        val sections = loaded.values
        val local = linkedMapOf<String, CustomResourceDefinition>()
        val global = linkedMapOf<String, CustomResourceDefinition>()
        val memory = linkedMapOf<String, LogicType>()
        for ((section, values) in sections) {
            val registry = when {
                section.startsWith("resource_") -> local
                section.startsWith("global_resource_") -> global
                else -> continue
            }
            val name = section.substringAfter("resource_")
            if (!identifier.matches(name) && !(ContentPackReadSession.current()?.nativeMod == true &&
                    name.matches(Regex("""[0-9]+[\p{L}_][\p{L}_0-9]*""")))) reject(ContentErrorCode.MALFORMED_SYNTAX, path, section, reason = "Invalid resource name")
            registry[name] = resource(path, section, name, values, loaded.origins[section to "iconImage"]?.path ?: path)
        }
        val core = sections["core"].orEmpty()
        for ((key, text) in core) {
            if (key != "defineUnitMemory" && !key.startsWith("@memory ")) continue
            val entries = if (key.startsWith("@memory ")) listOf("$text "+key.substringAfter(' ')) else text.split(',')
            for (item in entries) {
                val parts = item.trim().split(Regex("\\s+"))
                val array = parts.first().endsWith("[]")
                val type = when (parts.first().removeSuffix("[]").lowercase()) {
                    "bool", "boolean" -> LogicType.BOOLEAN
                    "number", "double", "float" -> LogicType.NUMBER
                    "string" -> LogicType.STRING
                    "unit" -> LogicType.UNIT
                    else -> null
                }
                if (type == null || parts.size != 2 || !validName(parts[1]) ||
                    parts[1] in memory || parts[1]+"[]" in memory || array && type == LogicType.STRING)
                    reject(ContentErrorCode.MALFORMED_SYNTAX, path, "core", key, item, "Invalid or duplicate memory declaration")
                memory[parts[1] + if (array) "[]" else ""] = type
            }
        }
        val tags = core["tags"]?.split(',')?.map { it.trim().lowercase() }?.toSet().orEmpty()
        if ("" in tags && ContentPackReadSession.current()?.nativeMod != true) reject(ContentErrorCode.MALFORMED_SYNTAX, path, "core", "tags", reason = "Empty tag")
        return CustomUnitSchema(local, global, memory, tags - "")
    }

    private fun resource(path: Path, section: String, name: String, values: Map<String, String>, iconSource: Path): CustomResourceDefinition {
        fun bad(key: String): Nothing = reject(ContentErrorCode.MALFORMED_SYNTAX, path, section, key, values[key], "Invalid resource field")
        fun flag(key: String) = values[key]?.let { it.toBooleanStrictOrNull() ?: bad(key) } ?: false
        fun number(key: String, default: Double = 0.0) = values[key]?.let { it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: bad(key) } ?: default
        val color = values["displayColor"]?.takeUnless { it == "IGNORE" && ContentPackReadSession.current()?.nativeMod == true }?.let {
            val hex = if (ContentPackReadSession.current()?.nativeMod == true)
                AnimationDecalEffectReader.namedColors[it.lowercase()] ?: it.removePrefix("#") else it.removePrefix("#")
            if (hex.length !in setOf(6, 8) || !hex.all { c -> c.digitToIntOrNull(16) != null }) bad("displayColor")
            hex.takeLast(6).toInt(16)
        } ?: 0xffffff
        fun display(key: String, default: String) = values[key]?.let {
            if (it.isBlank() && ContentPackReadSession.current()?.nativeMod == true) {
                ContentPackReadSession.current()?.noteTranslation(section,key,"Blank resource label replaced by its identifier")
                default
            } else it
        } ?: default
        val label = display("displayName", name)
        val min = number("minValue", -Double.MAX_VALUE)
        val max = number("maxValue", Double.MAX_VALUE)
        if (min > max) bad("maxValue")
        val short = display("displayNameShort",label)
        if (short.isBlank() || label.isBlank()) bad("displayName")
        return CustomResourceDefinition(name, label, short, color, flag("displayRoundedDown"), flag("displayWhenZero"),
            flag("hidden"), number("priority"), values["displayPrefix"].orEmpty(), values["displayPrefixWhenNegative"] ?: "-",
            values["iconImage"]?.let { SharedProceduralSprites.resolve(it)?.takeIf { ContentPackReadSession.current()?.nativeMod == true }
                ?: ContentPackReadSession.current()?.resolveNativeRoot(iconSource,it,section,"iconImage")
                ?: resolveReference(iconSource, it, section, "iconImage") },
            min, max, number("initialValue").coerceIn(min, max))
    }
}

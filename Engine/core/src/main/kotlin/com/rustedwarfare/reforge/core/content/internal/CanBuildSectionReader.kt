package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

internal object CanBuildSectionReader {
    val placementFields = setOf("anyRuleGroup", "searchTeam", "searchTags", "searchOffsetX", "searchOffsetY", "searchDistance",
        "minCount", "maxCount", "excludeIncompleteBuildings", "blocksPlacement", "cannotPlaceMessage", "cannotPlaceMessage_zh")
    val fields = setOf("name", "pos", "tech", "price", "forceNano", "isVisible", "isLocked", "isLockedMessage", "isLockedMessage_zh")

    fun rules(reader: CoreUnitSectionReader) = reader.sections.keys.filter { it.startsWith("placementRule_") }.map { section ->
        val row = reader.sections.getValue(section)
        val min = reader.integer(section, "minCount", 0)
        val max = reader.integer(section, "maxCount", Int.MAX_VALUE)
        val team = row["searchTeam"]?.lowercase() ?: "own"
        if (team !in setOf("own", "enemy", "ally", "allynotown", "any", "neutral", "notown"))
            reader.invalid(ContentErrorCode.BAD_REFERENCE, section, "searchTeam", team, "Unknown relation")
        if (min > max) reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, section, "minCount", reason = "Empty interval")
        PlacementRuleDefinition(row["anyRuleGroup"], team,
            row["searchTags"]?.split(',')?.map { it.trim().lowercase() }?.toSet().orEmpty(),
            reader.number(section, "searchOffsetX", 0.0, signed = true), reader.number(section, "searchOffsetY", 0.0, signed = true),
            reader.number(section, "searchDistance", positive = true), min, max,
            reader.optionalBoolean(section, "excludeIncompleteBuildings", false),
            reader.optionalBoolean(section, "blocksPlacement", true),
            row["cannotPlaceMessage"] ?: row["cannotPlaceMessage_zh"] ?: "Placement rule not met", row["cannotPlaceMessage_zh"])
    }

    fun read(reader: CoreUnitSectionReader, schema: CustomUnitSchema, native: Boolean = false): Map<String, BuildOption> {
        val options = linkedMapOf<String, BuildOption>()
        for ((section, row) in reader.sections) {
            if (!section.startsWith("canBuild_")) continue
            if (section == "canBuild_chassis" && "constructionTypes" in row) {
                if (row.keys.any { it !in setOf("constructionTypes", "forceNano") })
                    reader.invalid(ContentErrorCode.IDENTITY_CONFLICT, section, "constructionTypes", reason = "Use one build declaration")
                continue
            }
            fun bad(key: String, message: String): Nothing =
                reader.invalid(ContentErrorCode.BAD_REFERENCE, section, key, row[key], message)
            fun expression(key: String) = row[key]?.let {
                try { LogicBoolean.compile(it, schema) } catch (invalid: IllegalArgumentException) { bad(key, invalid.message.orEmpty()) }
            }
            val price = row["price"]?.let { text ->
                val costs = linkedMapOf<String, Double>()
                for (item in text.split(',')) {
                    val pair = item.split('=', ':').map { it.trim() }
                    val name = if (pair.size == 1) "credits" else pair.first()
                    val amount = pair.last().toDoubleOrNull()
                    if (pair.size > 2 || amount == null || !amount.isFinite() || amount < 0 || name in costs ||
                        name != "credits" && name !in schema.local && name !in schema.global ||
                        name == "credits" && (amount > 1e12 || amount != amount.toLong().toDouble()))
                        bad("price", "Invalid build cost $item")
                    costs[name] = amount
                }
                costs
            }
            for (entry in reader.required(section, "name").split(',')) {
                val id = entry.trim()
                if (id in options || !ContentPatterns.unitId(id, native || ContentPackReadSession.current()?.nativeMod == true)) bad("name", "Bad or duplicate build target $id")
                options[id] = BuildOption(id, reader.number(section, "pos", 0.0, signed = true),
                    row["tech"]?.let { reader.integer(section, "tech", positive = true) },
                    reader.optionalBoolean(section, "forceNano", false), price, expression("isVisible"), expression("isLocked"),
                    row["isLockedMessage"] ?: row["isLockedMessage_zh"] ?: "Locked", row["isLockedMessage_zh"])
            }
        }
        return options
    }
}

package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

internal object CanBuildSectionReader {
    val placementFields = setOf("anyRuleGroup", "anyRuleInGroup", "searchTeam", "searchTags", "searchOffsetX", "searchOffsetY", "searchDistance",
        "minCount", "maxCount", "excludeIncompleteBuildings", "blocksPlacement", "cannotPlaceMessage", "cannotPlaceMessage_zh")
    val fields = setOf("isLockedAlt", "isLockedAlt2", "isLockedAltMessage", "isLockedAlt2Message",
        "isLockedAltMessage_zh", "isLockedAlt2Message_zh", "addResources", "name", "pos", "tech", "price", "forceNano", "isVisible", "isLocked", "isLockedMessage", "isLockedMessage_zh")

    fun rules(reader: CoreUnitSectionReader) = reader.sections.keys.filter { it.startsWith("placementRule_") }.map { section ->
        val row = reader.sections.getValue(section)
        val min = reader.integer(section, "minCount", 0)
        val max = reader.integer(section, "maxCount", Int.MAX_VALUE)
        val team = row["searchTeam"]?.lowercase() ?: "own"
        if (team !in setOf("own", "enemy", "ally", "allynotown", "any", "neutral", "notown"))
            reader.invalid(ContentErrorCode.BAD_REFERENCE, section, "searchTeam", team, "Unknown relation")
        if (min > max) reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, section, "minCount", reason = "Empty interval")
        if ("anyRuleInGroup" in row && "anyRuleGroup" in row && row["anyRuleInGroup"] != row["anyRuleGroup"])
            reader.invalid(ContentErrorCode.IDENTITY_CONFLICT,section,"anyRuleInGroup",reason="Conflicting placement groups")
        PlacementRuleDefinition(row["anyRuleGroup"] ?: row["anyRuleInGroup"], team,
            row["searchTags"]?.split(',')?.map { it.trim().lowercase() }?.toSet().orEmpty(),
            reader.number(section, "searchOffsetX", 0.0, signed = true), reader.number(section, "searchOffsetY", 0.0, signed = true),
            if (reader.native && row["searchDistance"] == "Infinity") {
                reader.visualFallback(section,"searchDistance","Infinity placement search spans the whole map")
                1e9
            } else reader.number(section, "searchDistance", positive = true), min, max,
            reader.optionalBoolean(section, "excludeIncompleteBuildings", false),
            reader.optionalBoolean(section, "blocksPlacement", true),
            row["cannotPlaceMessage"] ?: row["cannotPlaceMessage_zh"] ?: "Placement rule not met", row["cannotPlaceMessage_zh"])
    }

    fun cost(text: String, signed: Boolean = false, customRebate: Boolean = false, known: (String) -> Boolean): Map<String, Double> {
        val costs = linkedMapOf<String, Double>()
        for (item in text.split(',')) {
            val parts = item.split('=', ':').map(String::trim)
            val key = if (parts.size == 1) "credits" else parts.first()
            val amount = parts.last().toDoubleOrNull()
            require(parts.size <= 2 && amount != null && amount.isFinite() && (amount >= 0 || signed && (customRebate || key in setOf("credits","ammo","energy"))) && key !in costs &&
                (if (key == "credits") amount in -1e12..1e12 && amount == amount.toLong().toDouble() else known(key) || signed && key in setOf("ammo","energy"))) {
                "Invalid build cost $item"
            }
            costs[key] = amount
        }
        return costs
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
                try { cost(text,reader.native,customRebate=true) { it in schema.local || it in schema.global } }
                catch (error: IllegalArgumentException) { bad("price", error.message ?: "Invalid build cost") }
            }
            val reward = row["addResources"]?.let { text ->
                try {
                    val flags = setOf("setFlag","unsetFlag")
                    cost(text,reader.native) {
                        it in schema.local || it in schema.global || it in standardResources || reader.native && it in flags
                    }.also { rewards ->
                        for ((key,value) in rewards) if (key in flags)
                            require(value.toInt() in 0..31 && value.toInt().toDouble() == value) { "Invalid flag index" }
                    }
                }
                catch (error: IllegalArgumentException) { bad("addResources", error.message ?: "Invalid build reward") }
            }.orEmpty()
            for (entry in reader.required(section, "name").split(',')) {
                val token = entry.trim()
                if (reader.native && token.equals("NONE", true)) {
                    reader.visualFallback(section,"name","An explicit NONE entry declares no product")
                    continue
                }
                val id = if (reader.native) nativeCommands.singleOrNull { it.equals(token,true) } ?: token else token
                if (reader.native && id.isEmpty()) {
                    if (row["name"]?.trim(',', ' ').isNullOrEmpty()) bad("name","No build target")
                    continue
                }
                if (id in options && !reader.native || !ContentPatterns.unitId(id, native || reader.native)) bad("name", "Bad or duplicate build target $id")
                if (reader.native && id in nativeCommands && (price != null || reward.isNotEmpty()))
                    bad("name","A built-in command cannot carry production costs or rewards")
                val option = BuildOption(id, reader.number(section, "pos", 0.0, signed = true),
                    row["tech"]?.let { reader.integer(section, "tech", positive = true) },
                    reader.optionalBoolean(section, "forceNano", false) && !(reader.native && id in nativeCommands), price,
                    expression("isVisible"), expression("isLocked"),
                    row["isLockedMessage"] ?: row["isLockedMessage_zh"] ?: "Locked", row["isLockedMessage_zh"], reward,
                    listOf("isLockedAlt","isLockedAlt2").mapNotNull { key ->
                        expression(key)?.let { ModLock(it,row[key+"Message"] ?: row[key+"Message_zh"]) }
                    })
                if (options.putIfAbsent(id,option) != null)
                    ContentPackReadSession.current()?.noteTranslation(section,"name","Repeated build target $id. The first explicit option takes precedence.")
            }
        }
        return options
    }
}

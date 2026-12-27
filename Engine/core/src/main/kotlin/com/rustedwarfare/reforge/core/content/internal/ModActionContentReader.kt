package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

internal object ModActionContentReader {
    val fields = setOf("autoTrigger", "autoTriggerCheckRate", "autoTriggerOnEvent", "autoTriggerOnEventRecursionLimit",
        "requireConditional", "isActive", "isLocked", "isVisible", "alsoTriggerAction", "alsoQueueAction",
        "alsoTriggerActionCondition", "alsoTriggerActionRepeat", "addActionCooldownTime", "buildSpeed", "price",
        "sendMessageTo", "sendMessageWithTags", "sendMessageWithData", "setUnitStats", "resetUnitStats", "setUnitMemory",
        "temporarilyAddTags", "temporarilyRemoveTags", "addResources", "addGlobalTeamTags", "removeGlobalTeamTags",
        "spawnUnits", "produceUnits", "deleteSelf", "convertTo", "convertTo_keepCurrentTags", "convertTo_keepCurrentFields",
        "addWaypoint_type", "addWaypoint_target_fromReference", "addWaypoint_position_offsetFromSelf",
        "addWaypoint_position_relativeOffsetFromSelf", "addWaypoint_position_fromAction", "addWaypoint_prepend",
        "clearAllWaypoints", "clearActiveWaypoint", "canPlayerCancel", "allowMultipleInQueue", "text", "description")
    private val events = setOf("created", "completeAndActive", "destroyed", "killedAnyUnit", "tookDamage", "queuedUpdate",
        "queueItemAdded", "queueItemCancelled", "teleported", "touchTargetSuccess", "newMessage")
    private val stats = setOf("maxhp", "maxshield", "movespeed", "shootdamagemultiplier", "damage",
        "shootdelaymultiplier", "firerate", "armour", "fogofwarsightrange", "hp", "shield")
    private val assignment = Regex("""([A-Za-z_][A-Za-z_0-9]*)\s*([+*/-]?=)\s*(.+)""")
    private val aliases = Regex("""(?i)'[^']*'|"[^"]*"|\b(eventSource|customTarget2|globalTeamTags|teamTags)\b""")
    private val tagCall = Regex("""(?i)\b(?:globalTeamTags|teamTags)\s*\(\s*includes\s*=\s*('[^']*'|"[^"]*"|\w+)\s*\)""")

    fun read(reader: CoreUnitSectionReader, values: MutableMap<String, MutableMap<String, String>>,
             schema: CustomUnitSchema): ModActionSet? {
        val sections = values.filterKeys { it.startsWith("action_") || it.startsWith("hiddenAction_") }
        val native = ContentPackReadSession.current()?.nativeMod == true
        val core = values["core"].orEmpty()
        val defaults = core.keys.any { it == "autoTriggerCheckRate" || it == "autoTriggerCooldownTime" }
        val dynamic = sections.filterValues { row ->
            row.keys.any { it in fields && it !in legacy } ||
                defaults && "autoTrigger" in row ||
                native && ("autoTrigger" in row || "addResources" in row || "convertTo" in row || "sendMessageTo" in row) &&
                row.keys.all { it in fields }
        }
        if (defaults && sections.values.none { "autoTrigger" in it })
            reader.invalid(ContentErrorCode.BAD_REFERENCE, "core", "autoTriggerCheckRate", reason = "Missing periodic action")
        if (dynamic.isEmpty()) return null
        val linked = sections.filter { (name, row) -> name in dynamic || row.keys.all(fields::contains) }.mapValues { (_, row) ->
            if ("autoTrigger" !in row || !defaults) row else row.toMutableMap().also {
                core["autoTriggerCheckRate"]?.let { rate -> it.putIfAbsent("autoTriggerCheckRate", rate) }
                core["autoTriggerCooldownTime"]?.let { cooldown -> it.putIfAbsent("addActionCooldownTime", cooldown) }
            }
        }
        val result = compile(schema, linked) { section, field, message ->
            reader.invalid(ContentErrorCode.BAD_REFERENCE, section, field, values[section]?.get(field), message)
        }
        for (section in linked.keys) values.remove(section)
        return result
    }

    private val legacy = setOf("text", "description", "autoTrigger", "convertTo", "addResources", "price", "buildSpeed",
        "isVisible", "isActive", "isLocked", "sendMessageTo", "sendMessageWithTags", "sendMessageWithData",
        "canPlayerCancel", "allowMultipleInQueue", "addActionCooldownTime")

    fun compile(schema: CustomUnitSchema, sections: Map<String, Map<String, String>>,
                invalid: (String, String, String) -> Nothing = { _, _, message -> throw IllegalArgumentException(message) }): ModActionSet {
        val actions = linkedMapOf<String, ModAction>()
        val names = sections.keys.map { it.substringAfter('_') }.toSet()
        for ((section, row) in sections) {
            val name = section.substringAfter('_')
            val parser = Parser(row, schema)
            try {
                require(name.isNotBlank() && name !in actions) { "Duplicate or empty action $name" }
                for (key in row.keys) if (key !in fields) invalid(section, key, "Unsupported action effect")
                val action = parser.parse(name, section.startsWith("hiddenAction_"))
                for (target in action.direct + action.queued) if (target !in names) {
                    invalid(section, if (target in action.direct) "alsoTriggerAction" else "alsoQueueAction", "Unknown action $target")
                }
                actions[name] = action
            } catch (bad: IllegalArgumentException) {
                invalid(section, parser.field, bad.message ?: "Invalid action")
            }
        }
        return ModActionSet(actions)
    }

    private class Parser(val row: Map<String, String>, val schema: CustomUnitSchema) {
        var field = row.keys.firstOrNull().orEmpty()
        fun get(key: String): String? = row[key]?.also { field = key }
        fun flag(key: String, default: Boolean = false) = get(key)?.lowercase()?.toBooleanStrict() ?: default
        fun items(key: String) = get(key)?.let {
            split(it, key == "spawnUnits" || key == "produceUnits")
        }.orEmpty()
        fun tags(key: String) = items(key).map { it.lowercase() }.toSet()
        fun node(raw: String, type: LogicType? = null): LogicNode {
            val text = raw.removePrefix("unitref ").trim()
            var event = false
            var target = false
            val fields = tagCall.replace(text) { call ->
                val value = call.groupValues[1].trim('\'', '"')
                require(value.isNotBlank() && '\'' !in value)
                "tags(includes='@team/$value')"
            }
            val normalized = aliases.replace(fields) { part ->
                when (part.value.lowercase()) {
                    "eventsource" -> "customTarget2".also { event = true }
                    "customtarget2" -> part.value.also { target = true }
                    else -> part.value
                }
            }
            require(!event || !target)
            val parsed = LogicBooleanParser(normalized, schema, schema.global.keys).parse()
            require(type == null || type == parsed.type) { "Expected $type" }
            return if (event) markEvent(parsed) else parsed
        }
        fun expr(key: String, type: LogicType = LogicType.BOOLEAN) = get(key)?.let { node(it, type) }
        fun assignments(key: String) = items(key).map {
            val (name, op, raw) = requireNotNull(assignment.matchEntire(it)).destructured
            val id = if (key == "setUnitStats") name.lowercase() else name
            val type = when (key) {
                "setUnitStats" -> LogicType.NUMBER.also { require(id in stats) { "Unknown stat $id" } }
                "setUnitMemory" -> requireNotNull(schema.memory[id]) { "Unknown memory $id" }
                else -> null
            }
            require(op == "=" || type == LogicType.NUMBER)
            ModAssignment(id, op, node(raw, type))
        }
        fun resources(key: String): Map<String, Double> {
            val result = linkedMapOf<String, Double>()
            for (entry in items(key)) {
                val parts = entry.split('=', ':').map(String::trim)
                val id = if (parts.size == 1) "credits" else parts.first()
                require(parts.size <= 2 && (id == "credits" || id in schema.local || id in schema.global)) { "Unknown resource $id" }
                val amount = parts.last().finite()
                require(id !in result && (key != "price" || amount >= 0))
                require(id != "credits" || amount == amount.toLong().toDouble() && amount in -1e12..1e12)
                result[id] = amount
            }
            return result
        }
        fun filters() = items("autoTriggerOnEvent").map {
            val (kind, args) = descriptor(it)
            require(kind in events && args.keys.all { key -> key == "withTag" } && (args.isEmpty() || kind == "newMessage"))
            ModEventFilter(kind, args["withTag"]?.lowercase(), get("autoTriggerOnEventRecursionLimit")?.toInt()?.also { n ->
                require(n in 0..32)
            } ?: 8)
        }
        fun waypoint(): ModWaypoint? {
            val kind = get("addWaypoint_type")?.lowercase()
            if (kind == null) {
                require(row.keys.none { it.startsWith("addWaypoint_") })
                return null
            }
            require(kind in setOf("move", "attackmove", "guard", "patrol", "attack", "follow", "loadinto"))
            val target = expr("addWaypoint_target_fromReference", LogicType.UNIT)
            val relative = "addWaypoint_position_relativeOffsetFromSelf" in row
            val point = flag("addWaypoint_position_fromAction")
            val offset = items(if (relative) "addWaypoint_position_relativeOffsetFromSelf" else "addWaypoint_position_offsetFromSelf")
            require(listOf(target != null, point, offset.isNotEmpty()).count { it } == 1)
            require(!relative || "addWaypoint_position_offsetFromSelf" !in row)
            require(offset.isEmpty() || offset.size == 2)
            require(target != null || kind in setOf("move", "attackmove", "patrol"))
            return ModWaypoint(kind, target, offset.firstOrNull()?.finite() ?: 0.0, offset.lastOrNull()?.finite() ?: 0.0,
                relative, flag("addWaypoint_prepend"), point)
        }
        fun parse(name: String, hidden: Boolean): ModAction {
            val rate = when (get("autoTriggerCheckRate")) {
                null, "everyFrame" -> 1
                "every4Frames" -> 4
                "every8Frames" -> 8
                else -> throw IllegalArgumentException("Invalid check rate")
            }
            val delay = get("addActionCooldownTime")?.ticks() ?: 0.0
            val build = get("buildSpeed")?.let { if (it.endsWith('s')) it.ticks() else 1.0 / it.finite() } ?: 1.0
            require(delay >= 0 && build.isFinite() && build >= 0)
            val message = expr("sendMessageTo", LogicType.UNIT)
            require("autoTriggerCheckRate" !in row || "autoTrigger" in row)
            require("autoTriggerOnEventRecursionLimit" !in row || "autoTriggerOnEvent" in row)
            require("alsoTriggerAction" in row || "alsoTriggerActionRepeat" !in row && "alsoTriggerActionCondition" !in row)
            require("convertTo" in row || "convertTo_keepCurrentFields" !in row && "convertTo_keepCurrentTags" !in row)
            require(message != null || "sendMessageWithTags" !in row && "sendMessageWithData" !in row)
            val keep = get("convertTo_keepCurrentFields")?.let { tags("convertTo_keepCurrentFields") }
            require(keep == null || keep.all { it in stats })
            return ModAction(name, hidden, expr("autoTrigger"), rate, delay, filters(), expr("requireConditional"),
                expr("isActive"), expr("isLocked"), expr("isVisible"), items("alsoTriggerAction"), items("alsoQueueAction"),
                expr("alsoTriggerActionCondition"), expr("alsoTriggerActionRepeat", LogicType.NUMBER), build, message,
                tags("sendMessageWithTags"), assignments("sendMessageWithData"), assignments("setUnitMemory"),
                assignments("setUnitStats"), flag("resetUnitStats"), tags("temporarilyAddTags"), tags("temporarilyRemoveTags"),
                tags("addGlobalTeamTags"), tags("removeGlobalTeamTags"), resources("price"), resources("addResources"),
                (items("spawnUnits") + items("produceUnits")).map(::spawn), waypoint(), flag("clearAllWaypoints"),
                flag("clearActiveWaypoint"), flag("deleteSelf"), get("convertTo"), flag("convertTo_keepCurrentTags", true),
                keep, flag("canPlayerCancel", true), flag("allowMultipleInQueue", true))
        }
    }

    private fun markEvent(node: LogicNode): LogicNode = when (node) {
        is LogicNode.Property -> LogicNode.Property(node.type, node.receiver?.let(::markEvent),
            if (node.key == "customtarget2") "eventsource" else node.key, node.member, node.args)
        is LogicNode.Operation -> LogicNode.Operation(node.type, node.op, markEvent(node.left), node.right?.let(::markEvent))
        else -> node
    }

    private fun String.finite() = toDouble().also { require(it.isFinite()) }
    private fun String.ticks() = (if (endsWith('s')) dropLast(1).finite() * 60 else finite()).also { require(it.isFinite()) }

    private fun spawn(raw: String): ModSpawn {
        val (id, args) = descriptor(raw)
        val type = id.substringBefore('*').trim()
        val count = id.substringAfter('*', "1").trim().toInt()
        require(type.isNotBlank() && count in 1..10000)
        val options = args.toMutableMap()
        fun number(key: String, default: Double = 0.0) = options.remove(key)?.finite() ?: default
        fun flag(key: String) = options.remove(key)?.lowercase()?.toBooleanStrict() ?: false
        val chance = number("spawnChance", 1.0)
        val random = number("offsetRandomXY")
        val spawn = ModSpawn(type, count, chance, flag("alwayStartDirAtZero"), number("offsetX"), number("offsetY"),
            number("offsetDir"), number("offsetRandomX", random), number("offsetRandomY", random), number("offsetRandomDir"),
            flag("neutralTeam"), flag("setToTeamOfLastAttacker"), options.remove("team"), flag("relativeOffset"))
        require(options.isEmpty() && chance in 0.0..1.0 && listOf(spawn.neutral, spawn.attacker, spawn.owner != null).count { it } <= 1)
        return spawn
    }

    private fun descriptor(raw: String): Pair<String, Map<String, String>> {
        if ('(' !in raw) return raw to emptyMap()
        require(raw.endsWith(')'))
        val options = linkedMapOf<String, String>()
        for (item in split(raw.substringAfter('(').dropLast(1))) {
            val parts = item.split('=', limit = 2)
            require(parts.size == 2 && options.put(parts[0].trim(), parts[1].trim().trim('\'', '"')) == null)
        }
        return raw.substringBefore('(').trim() to options
    }

    private fun split(raw: String, unitList: Boolean = false): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        var quote: Char? = null
        var start = 0
        for ((index, ch) in raw.withIndex()) {
            if (quote != null) {
                if (ch == quote) quote = null
            } else when (ch) {
                '\'', '"' -> if (!unitList || depth > 0) quote = ch
                '(' -> depth++
                ')' -> require(--depth >= 0)
                ',' -> if (depth == 0) {
                    parts.add(raw.substring(start, index).trim())
                    start = index + 1
                }
            }
        }
        parts.add(raw.substring(start).trim())
        require(quote == null && depth == 0 && parts.none { it.isEmpty() })
        return parts
    }
}

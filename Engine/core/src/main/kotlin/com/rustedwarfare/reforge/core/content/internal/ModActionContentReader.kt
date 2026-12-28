package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

internal object ModActionContentReader {
    private val mountKeys = setOf("attachments_onlyOnSlots","attachments_addNewUnits","attachments_deleteNumUnits",
        "attachments_disconnect","attachments_unload","disconnectFromParent","forceUnloadTransportNow",
        "forceUnloadTransportNow_onlyOnSlot","startUnloadingTransport","deleteNumUnitsFromTransport",
        "deleteNumUnitsFromTransport_onlyWithTags")
    val fields = mountKeys + setOf("resourceAmount", "resourceAmount_setValue", "addResourcesScaledByAIHandicaps",
        "streamingCost", "convertResource_from", "convertResource_to", "convertResource_multiplyAmountBy", "convertResource_maxAmount",
        "setBodyRotation", "setHeight", "highPriorityQueue", "setResourcesWithLogic", "addResourcesWithLogic", "resetCustomTimer", "addEnergy",
        "takeResources", "takeResources_includeUnitsWithinRange", "takeResources_includeUnitsWithinRange_team",
        "takeResources_excludeUnitsWithoutTags", "takeResources_includeReference", "takeResources_maxUnits",
        "takeResources_triggerActionForEach", "takeResources_searchOnly", "takeResources_saveFirstUnitToCustomTarget1",
        "takeResources_saveFirstUnitToCustomTarget2", "takeResources_includeParent", "takeResources_includeUnitsInTransport",
        "takeResources_discardCollected", "takeResources_keepResourcesOnTarget", "takeResources_excludeUnitsWithoutAllResources",
        "takeResources_directTransferStoppingAtZero", "takeResources_excludeUnitsWithTheseResources",
        "takeResources_excludeUnitsWithoutCustomTarget1EqualTo", "takeResources_triggerActionIfAnyCollected",
        "takeResources_triggerActionIfNoneCollected", "alsoTriggerOrQueueActionConditional", "teleportTo", "switchToTeam", "switchToAggressiveTeam", "switchToNeutralTeam",
        "whenBuilding_temporarilyConvertTo", "onlyOneUnitAtATime", "isLockedAlt", "isLockedAlt2", "isLockedMessage",
        "isLockedAltMessage", "isLockedAlt2Message", "addWaypoint_maxTime", "addWaypoint_target_nearestUnit_tagged",
        "addWaypoint_target_nearestUnit_team", "addWaypoint_target_nearestUnit_maxRange", "addWaypoint_position_fromReference",
        "addWaypoint_position_randomOffsetFromSelf", "fireTurretXAtGround", "fireTurretXAtGround_withOffset",
        "fireTurretXAtGround_withProjectile", "fireTurretXAtGround_withTarget", "fireTurretXAtGround_count",
        "fireTurretXAtGround_onlyOverPassableTileOf", "autoTrigger", "autoTriggerCheckRate", "autoTriggerOnEvent", "autoTriggerOnEventRecursionLimit",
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
    private val stats = setOf("maxattackrange", "maxhp", "maxshield", "movespeed", "shootdamagemultiplier", "damage",
        "shootdelaymultiplier", "firerate", "armour", "fogofwarsightrange", "hp", "shield")
    private val assignment = Regex("""([\p{L}_][\p{L}_0-9]*)\s*([+*/-]?=)\s*(.+)""")

    fun read(reader: CoreUnitSectionReader, values: MutableMap<String, MutableMap<String, String>>,
             schema: CustomUnitSchema): ModActionSet? {
        val sections = values.filterKeys { it.startsWith("action_") || it.startsWith("hiddenAction_") }
        val native = ContentPackReadSession.current()?.nativeMod == true
        val core = values["core"].orEmpty()
        val defaults = core.keys.any { it == "autoTriggerCheckRate" || it == "autoTriggerCooldownTime" }
        val dynamic = sections.filterValues { row ->
            row.keys.any { it in fields && it !in legacy } || "resourceAmount_setValue" in row && "convertTo" !in row ||
                defaults && "autoTrigger" in row ||
                native && ("isVisible" in row || "isActive" in row || "highPriorityQueue" in row || "takeResources" in row || "fireTurretXAtGround" in row || "autoTrigger" in row || "addResources" in row || "convertTo" in row || "sendMessageTo" in row) &&
                row.keys.all { it in fields }
        }
        if (!native && defaults && sections.values.none { "autoTrigger" in it })
            reader.invalid(ContentErrorCode.BAD_REFERENCE, "core", "autoTriggerCheckRate", reason = "Missing periodic action")
        val parser = Parser(core, schema)
        val rules = try {
            parser.rules(native)
        } catch (bad: IllegalArgumentException) {
            reader.invalid(ContentErrorCode.BAD_REFERENCE, "core", parser.field, core[parser.field], bad.message ?: "Invalid rules")
        }
        if (dynamic.isEmpty() && rules == ModRules()) return null
        val linked = sections.filter { (name, row) -> name in dynamic || row.keys.all(fields::contains) }.mapValues { (_, row) ->
            if ("autoTrigger" !in row || !defaults) row else row.toMutableMap().also {
                core["autoTriggerCheckRate"]?.let { rate -> it.putIfAbsent("autoTriggerCheckRate", rate) }
                core["autoTriggerCooldownTime"]?.let { cooldown -> it.putIfAbsent("addActionCooldownTime", cooldown) }
            }
        }
        val result = compile(schema, linked, rules) { section, field, message ->
            reader.invalid(ContentErrorCode.BAD_REFERENCE, section, field, values[section]?.get(field), message)
        }
        for (section in linked.keys) values.remove(section)
        return result
    }

    private val legacy = setOf("resourceAmount_setValue", "highPriorityQueue", "takeResources", "takeResources_includeParent", "takeResources_discardCollected",
        "fireTurretXAtGround", "fireTurretXAtGround_withProjectile",
        "fireTurretXAtGround_onlyOverPassableTileOf", "text", "description", "autoTrigger", "convertTo", "addResources", "price", "buildSpeed",
        "isVisible", "isActive", "isLocked", "sendMessageTo", "sendMessageWithTags", "sendMessageWithData",
        "canPlayerCancel", "allowMultipleInQueue", "addActionCooldownTime")

    fun compile(schema: CustomUnitSchema, sections: Map<String, Map<String, String>>,
                rules: ModRules = ModRules(), invalid: (String, String, String) -> Nothing = { _, _, message -> throw IllegalArgumentException(message) }): ModActionSet {
        val actions = linkedMapOf<String, ModAction>()
        val names = sections.keys.map { it.substringAfter('_') }.toSet()
        for ((section, row) in sections) {
            val name = section.substringAfter('_')
            val parser = Parser(row, schema)
            try {
                require(name.isNotBlank() && name !in actions) { "Duplicate or empty action $name" }
                for (key in row.keys) if (key !in fields) invalid(section, key, "Unsupported action effect")
                val action = parser.parse(name, section.startsWith("hiddenAction_"))
                action.take?.let { take ->
                    for (target in take.each + take.any + take.none) if (target !in names)
                        invalid(section, "takeResources", "Unknown action $target")
                }
                for (target in action.direct + action.queued) if (target !in names) {
                    invalid(section, if (target in action.direct) "alsoTriggerAction" else "alsoQueueAction", "Unknown action $target")
                }
                actions[name] = action
            } catch (bad: IllegalArgumentException) {
                invalid(section, parser.field, bad.message ?: "Invalid action")
            }
        }
        return ModActionSet(actions, rules)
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
            val parsed = LogicBooleanParser(text, schema, schema.global.keys).parse()
            require(type == null || type == parsed.type) { "Expected $type" }
            return parsed
        }
        private fun teamChange(): LogicNode? = listOfNotNull(
            expr("switchToTeam", LogicType.NUMBER),
            if (flag("switchToAggressiveTeam")) node("-2", LogicType.NUMBER) else null,
            if (flag("switchToNeutralTeam")) node("-1", LogicType.NUMBER) else null,
        ).also { require(it.size <= 1) }.singleOrNull()

        fun expr(key: String, type: LogicType = LogicType.BOOLEAN) = get(key)?.let { node(it, type) }
        fun assignments(key: String) = items(key).map {
            val (name, op, raw) = requireNotNull(assignment.matchEntire(it)).destructured
            val id = if (key == "setUnitStats") name.lowercase() else name
            val type = when (key) {
                "setUnitStats" -> LogicType.NUMBER.also { require(id in stats) { "Unknown stat $id" } }
                "setUnitMemory", "updateUnitMemory" -> requireNotNull(schema.memory[id]) { "Unknown memory $id" }
                else -> null
            }
            require(op == "=" || type == LogicType.NUMBER)
            val value = node(raw, type)
            if (op == "/=" && (value as? LogicNode.Constant)?.value?.let { it == 0.0 } != false)
                ContentPackReadSession.current()?.takeIf { it.nativeMod }?.noteBoundedDivision(it)
            ModAssignment(id, op, value)
        }
        fun resources(key: String): Map<String, Double> {
            val result = linkedMapOf<String, Double>()
            for (entry in items(key)) {
                val parts = entry.split('=', ':').map(String::trim)
                val id = if (parts.size == 1) "credits" else parts.first()
                require(parts.size <= 2 && (id in standardResources || id in schema.local || id in schema.global)) { "Unknown resource $id" }
                val amount = parts.last().finite()
                require(id !in result && (key != "price" || amount >= 0))
                require(id != "credits" || amount == amount.toLong().toDouble() && amount in -1e12..1e12)
                result[id] = amount
            }
            return result
        }
        fun changes(key: String, logic: Boolean = false) = items(key).map { item ->
            val parts = item.split('=', ':', limit = 2).map(String::trim)
            val id = if (parts.size == 1) "credits" else parts[0]
            val bit = id == "setFlag" || id == "unsetFlag"
            require(bit || id in schema.local || id in schema.global || id in standardResources) { "Unknown resource $id" }
            val value = if (logic && !bit) node(parts.last(), LogicType.NUMBER) else {
                val amount = parts.last().finite()
                if (bit) require(amount.toInt() in 0..31 && amount.toInt().toDouble() == amount)
                LogicNode.Constant(LogicType.NUMBER, amount)
            }
            ModAssignment(id, "=", value)
        }

        fun rules(native: Boolean): ModRules {
            flag("autoTriggerCooldownTime_allowDangerousHighCPU")
            val memory = assignments("updateUnitMemory")
            require(memory.isNotEmpty() || "updateUnitMemoryRate" !in row)
            val custom = native || "resourceRate" in row || "generation_active" in row || "generation_free" in row ||
                get("generation_resources")?.removePrefix("credits=")?.toDoubleOrNull() == null && "generation_resources" in row
            val generation = if (custom) changes("generation_resources") + changes("generation_credits") else emptyList()
            val delay = if (custom) get("generation_delay")?.ticks() ?: 40.0 else 40.0
            require(delay > 0 || native && delay == 0.0)
            val rate = get("updateUnitMemoryRate")?.ticks() ?: 0.0
            require(rate >= 0)
            val aggressive = flag("createOnAggressiveTeam")
            val lastAttacker = flag("unitsSpawnedOnDeath_setToTeamOfLastAttacker")
            val spawns = items("unitsSpawnedOnDeath").filterNot { it.equals("NONE", true) }.map {
                val spawn = spawn(it)
                if (lastAttacker) spawn.copy(attacker = true) else spawn
            }
            val neutral = flag("createNeutral")
            return ModRules(memory, rate, generation, if (delay == 0.0) 1.0 else delay, expr("generation_active"), flag("generation_free"),
                flag("canNotBeDamaged"), flag("disableDeathOnZeroHp"), flag("disableAllUnitCollisions"),
                flag("ignoreInUnitCapCalculation"), flag("isUnrepairableUnit"), flag("canNotBeGivenOrdersByPlayer"),
                tags("canOnlyBeAttackedByUnitsWithTags"), neutral || aggressive, flag("stayNeutral"), flag("isBug"),
                flag("explodeOnDeath", true), spawns,
                get("fireTurretXAtSelfOnDeath")?.takeUnless { it.equals("NONE", true) }, aggressive, balances())
        }

        private fun balances(): BalanceRules {
            fun held(key: String) = resources(key).also { entries ->
                require(entries.keys.all { it == "credits" || it in schema.local || it in schema.global })
            }
            fun positive(key: String, default: Double) = get(key)?.finite()?.also { require(it in 0.0..1e12) } ?: default
            val count = get("resourceMaxConcurrentReclaimingThis")?.toInt()?.also { require(it > 0) }
            return BalanceRules(held("borrowResourcesWhileAlive"),held("borrowResourcesWhileBuilt"),flag("startEnergyAtZero"),
                positive("resourceRate",1.0),tags("canReclaimResourcesOnlyWithTags"),
                positive("canReclaimResourcesNextSearchRange",0.0),positive("resourceReclaimMultiplier",1.0),count ?: Int.MAX_VALUE)
        }

        private fun resourceName(key: String) = requireNotNull(get(key)).also {
            require(it in standardResources || it in schema.local || it in schema.global) { "Unknown resource $it" }
        }

        private fun amount(): List<ModAssignment> {
            if ("resourceAmount" !in row && "resourceAmount_setValue" !in row) return emptyList()
            val resource = resourceName("resourceAmount")
            val value = requireNotNull(get("resourceAmount_setValue")).finite()
            return listOf(ModAssignment(resource,"=",LogicNode.Constant(LogicType.NUMBER,value)))
        }

        private fun exchange(): ResourceExchange? {
            if (row.keys.none { it.startsWith("convertResource_") }) return null
            val from = resourceName("convertResource_from")
            val to = resourceName("convertResource_to")
            val scale = get("convertResource_multiplyAmountBy")?.finite() ?: 1.0
            val limit = get("convertResource_maxAmount")?.finite() ?: Double.MAX_VALUE
            require(from != to && limit >= 0 && scale >= 0)
            return ResourceExchange(from,to,scale,limit)
        }

        fun take(): ModTake? {
            if (row.keys.none { it == "takeResources" || it.startsWith("takeResources_") }) return null
            val radius = get("takeResources_includeUnitsWithinRange")?.finite()?.also { require(it >= 0) }?.coerceAtMost(1e9)
            val team = get("takeResources_includeUnitsWithinRange_team")?.lowercase() ?: "own"
            require(team in setOf("own", "ally", "allied", "allynotown", "enemy", "any", "neutral", "notown"))
            val ref = expr("takeResources_includeReference", LogicType.UNIT)
            val parent = flag("takeResources_includeParent")
            val passengers = flag("takeResources_includeUnitsInTransport")
            require(radius != null || ref != null || parent || passengers)
            val search = flag("takeResources_searchOnly")
            val amount = resources("takeResources")
            require(!search || amount.isEmpty())
            val partial = flag("takeResources_directTransferStoppingAtZero")
            return ModTake(amount, radius, team, tags("takeResources_excludeUnitsWithoutTags"), ref,
                get("takeResources_maxUnits")?.toInt()?.also { require(it > 0) } ?: if (search) 100 else 1,
                items("takeResources_triggerActionForEach"), search, flag("takeResources_saveFirstUnitToCustomTarget1"),
                flag("takeResources_saveFirstUnitToCustomTarget2"), parent, passengers, flag("takeResources_discardCollected"),
                flag("takeResources_keepResourcesOnTarget"), flag("takeResources_excludeUnitsWithoutAllResources", !partial),
                partial, resources("takeResources_excludeUnitsWithTheseResources"),
                expr("takeResources_excludeUnitsWithoutCustomTarget1EqualTo", LogicType.UNIT),
                items("takeResources_triggerActionIfAnyCollected"), items("takeResources_triggerActionIfNoneCollected"))
        }

        fun locks() = listOf("isLocked", "isLockedAlt", "isLockedAlt2").mapNotNull { key ->
            val message = get(key + "Message")
            val condition = expr(key)
            require(message == null || condition != null)
            condition?.let { ModLock(it, message) }
        }

        fun fire(): ModFire? {
            val turret = get("fireTurretXAtGround")
            if (turret == null) {
                require(row.keys.none { it.startsWith("fireTurretXAtGround_") })
                return null
            }
            val offset = items("fireTurretXAtGround_withOffset")
            require(offset.isEmpty() || offset.size == 2)
            return ModFire(turret, if (offset.isEmpty()) null else offset[0].finite() to offset[1].finite(),
                expr("fireTurretXAtGround_withTarget", LogicType.UNIT), get("fireTurretXAtGround_withProjectile"),
                get("fireTurretXAtGround_count")?.toInt()?.also { require(it in 1..10000) } ?: 1,
                get("fireTurretXAtGround_onlyOverPassableTileOf")?.let { MovementType.valueOf(it.uppercase()) })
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
            val nearest = row.keys.any { it.startsWith("addWaypoint_target_nearestUnit_") }
            val from = expr("addWaypoint_target_fromReference", LogicType.UNIT)
            val reference = expr("addWaypoint_position_fromReference", LogicType.UNIT)
            require(listOf(nearest, from != null, reference != null).count { it } <= 1)
            val target = if (!nearest) from ?: reference else {
                val range = get("addWaypoint_target_nearestUnit_maxRange")?.finite() ?: 10000.0
                val team = get("addWaypoint_target_nearestUnit_team") ?: "own"
                val tag = get("addWaypoint_target_nearestUnit_tagged")?.let { ",withTag='$it'" }.orEmpty()
                node("nearestUnit(withinRange=$range,relation='$team'$tag)", LogicType.UNIT)
            }
            val random = "addWaypoint_position_randomOffsetFromSelf" in row
            val relative = "addWaypoint_position_relativeOffsetFromSelf" in row
            val point = flag("addWaypoint_position_fromAction")
            val offset = items(when {
                relative -> "addWaypoint_position_relativeOffsetFromSelf"
                random -> "addWaypoint_position_randomOffsetFromSelf"
                else -> "addWaypoint_position_offsetFromSelf"
            })
            require(!random || !relative && "addWaypoint_position_offsetFromSelf" !in row)
            require(listOf(target != null, point, offset.isNotEmpty()).count { it } == 1)
            require(!relative || "addWaypoint_position_offsetFromSelf" !in row)
            require(offset.isEmpty() || offset.size == 2)
            require(target != null || kind in setOf("move", "attackmove", "patrol"))
            return ModWaypoint(kind, target, offset.firstOrNull()?.finite() ?: 0.0, offset.lastOrNull()?.finite() ?: 0.0,
                relative, flag("addWaypoint_prepend"), point, random, get("addWaypoint_maxTime")?.ticks()?.also { require(it >= 0.0) })
        }
        private fun mounts(): MountChange? {
            if (row.keys.none { it in mountKeys }) return null
            fun count(key: String) = get(key)?.toInt()?.also { require(it >= 0) } ?: 0
            fun enabled(key: String) = get(key)?.let {
                when (it.lowercase()) {
                    "1", "true" -> true
                    "0", "false" -> false
                    else -> throw IllegalArgumentException("Invalid boolean $key")
                }
            } ?: false
            val selected = tags("attachments_onlyOnSlots")
            val additions = get("attachments_addNewUnits")?.let { split(it,true) }.orEmpty().map { value ->
                val (kind,args) = descriptor(value)
                val type = kind.substringBefore('*').trim()
                val qty = kind.substringAfter('*',"1").trim().toInt()
                require(type.isNotEmpty() && qty in 1..10000 && args.keys.all { it == "addResources" })
                val resources = args["addResources"]?.let { text ->
                    val pair = text.split('=', ':',limit=2)
                    require(pair.size == 2 && pair[0].isNotBlank())
                    mapOf(pair[0].trim() to pair[1].trim().finite())
                }.orEmpty()
                MountAddition(type,qty,resources)
            }
            val force = enabled("forceUnloadTransportNow")
            require("deleteNumUnitsFromTransport_onlyWithTags" !in row || "deleteNumUnitsFromTransport" in row)
            val slot = get("forceUnloadTransportNow_onlyOnSlot")?.takeUnless { it == "IGNORE" }?.toInt()
            require(slot == null || force && slot >= 0)
            return MountChange(selected,additions,count("attachments_deleteNumUnits"),enabled("attachments_disconnect"),
                enabled("attachments_unload"),enabled("disconnectFromParent"),force,slot,enabled("startUnloadingTransport"),
                count("deleteNumUnitsFromTransport"),tags("deleteNumUnitsFromTransport_onlyWithTags"))
        }

        fun parse(name: String, hidden: Boolean): ModAction {
            val rate = when (get("autoTriggerCheckRate")) {
                null, "everyFrame" -> 1
                "every4Frames" -> 4
                "every8Frames" -> 8
                else -> throw IllegalArgumentException("Invalid check rate")
            }
            val delay = get("addActionCooldownTime")?.ticks() ?: 0.0
            val build = get("buildSpeed")?.let {
                if (it.endsWith('s')) it.ticks() else {
                    val speed = it.finite()
                    if (speed == 0.0 && ContentPackReadSession.current()?.nativeMod == true) 0.0 else 1.0 / speed
                }
            } ?: 1.0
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
                tags("addGlobalTeamTags"), tags("removeGlobalTeamTags"), resources("price"), changes("addResources"),
                (items("spawnUnits") + items("produceUnits")).map(::spawn), waypoint(), flag("clearAllWaypoints"),
                flag("clearActiveWaypoint"), flag("deleteSelf"), get("convertTo"), flag("convertTo_keepCurrentTags", true),
                keep, flag("canPlayerCancel", true), flag("allowMultipleInQueue", true),
                amount() + changes("setResourcesWithLogic", true), changes("addResourcesWithLogic", true) +
                    get("addEnergy")?.let { listOf(ModAssignment("energy", "=", node(it, LogicType.NUMBER))) }.orEmpty(),
                take(), expr("resetCustomTimer"), flag("onlyOneUnitAtATime"), get("whenBuilding_temporarilyConvertTo"),
                locks(), expr("alsoTriggerOrQueueActionConditional"), expr("teleportTo", LogicType.UNIT),
                teamChange(), fire(), get("text"),
                expr("setBodyRotation",LogicType.NUMBER), expr("setHeight",LogicType.NUMBER), flag("highPriorityQueue"),mounts(),
                resources("streamingCost").also { cost -> require(cost.values.all { it >= 0 }) },
                changes("addResourcesScaledByAIHandicaps"), exchange())
        }
    }

    private fun String.finite() = toDouble().also { require(it.isFinite()) }
    private fun String.ticks() = (if (endsWith('s')) dropLast(1).finite() * 60 else finite()).also { require(it.isFinite()) }

    private fun spawn(raw: String): ModSpawn {
        val (id, args) = descriptor(raw)
        val type = id.substringBefore('*').trim()
        val count = id.substringAfter('*', "1").trim().toInt()
        require(type.isNotBlank() && count in 1..10000)
        val options = linkedMapOf<String, String>()
        for ((key, value) in args) require(options.put(key.lowercase(), value) == null) { "Duplicate spawn parameter $key" }
        fun number(key: String, default: Double = 0.0) = options.remove(key.lowercase())?.finite() ?: default
        fun flag(key: String) = options.remove(key.lowercase())?.lowercase()?.toBooleanStrict() ?: false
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

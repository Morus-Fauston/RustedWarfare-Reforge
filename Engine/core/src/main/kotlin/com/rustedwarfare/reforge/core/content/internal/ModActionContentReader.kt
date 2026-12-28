package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

internal object ModActionContentReader {
    private val optionalLists = setOf("tags","alsoTriggerAction","alsoQueueAction","temporarilyAddTags","temporarilyRemoveTags",
        "addGlobalTeamTags","removeGlobalTeamTags","sendMessageWithTags","spawnUnits","produceUnits","unitsSpawnedOnDeath")
    private val mountKeys = setOf("attachments_onlyOnSlots","attachments_addNewUnits","attachments_deleteNumUnits",
        "attachments_disconnect","attachments_unload","disconnectFromParent","forceUnloadTransportNow",
        "forceUnloadTransportNow_onlyOnSlot","startUnloadingTransport","deleteNumUnitsFromTransport",
        "deleteNumUnitsFromTransport_onlyWithTags")
    private val controlKeys = setOf("id", "tags", "addActionCooldownApplyToActions", "addActionCooldownFor",
        "addAllActionCooldownsTime", "addAllActionCooldownsFor", "resetToDefaultTags", "offsetSelfAbsolute",
        "setCustomTarget1", "setCustomTarget2", "alsoTriggerOrQueueActionWithTarget", "shrinkArrays",
        "whenBuilding_cannotMove", "whenBuilding_rotateTo", "whenBuilding_rotateTo_orBackwards",
        "whenBuilding_rotateTo_aimAtActionTarget", "whenBuilding_rotateTo_waitTillRotated",
        "whenBuilding_rotateTo_rotateTurretX", "whenBuilding_triggerAction", "buildSpeed_ignoreFactorySpeedModifiers",
        "setBuilt", "removeAllQueuedItemsWithoutRefund", "refundAllQueuedItems", "isLockedIfGameModeNoNuke")
    val fields = controlKeys + mountKeys + setOf("guiBuildUnit","resourceAmount", "resourceAmount_setValue", "resourceAmount_addOtherResource", "addResourcesScaledByAIHandicaps",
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
        "whenBuilding_temporarilyConvertTo_keepFields","whenBuilding_temporarilyConvertTo", "onlyOneUnitAtATime", "isLockedAlt", "isLockedAlt2", "isLockedMessage",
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
        "addWaypoint_unitType", "addWaypoint_target_mapMustBeReachable", "addWaypoint_triggerActionIfFailed",
        "addWaypoint_triggerActionIfMatched", "addWaypoint_target_randomUnit_tagged", "addWaypoint_target_randomUnit_team",
        "addWaypoint_target_randomUnit_maxRange", "addWaypoint_type", "addWaypoint_target_fromReference", "addWaypoint_position_offsetFromSelf",
        "addWaypoint_position_relativeOffsetFromSelf", "addWaypoint_position_fromAction", "addWaypoint_prepend",
        "clearAllWaypoints", "clearActiveWaypoint", "canPlayerCancel", "allowMultipleInQueue", "text", "description", "text_zh", "description_zh")
    private val actionLinks = setOf("alsoTriggerAction","alsoQueueAction","whenBuilding_triggerAction",
        "takeResources_triggerActionForEach","takeResources_triggerActionIfAnyCollected","takeResources_triggerActionIfNoneCollected",
        "addWaypoint_triggerActionIfFailed","addWaypoint_triggerActionIfMatched")
    private val events = setOf("leftTransport","enteredTransport","queuedUnitFinished","created", "completeAndActive", "destroyed", "killedAnyUnit", "tookDamage", "queuedUpdate",
        "queueItemAdded", "queueItemCancelled", "teleported", "touchTargetSuccess", "newMessage",
        "transportingNewUnit", "teamChanged", "attachmentRemoved", "transportUnloadedOrRemovedUnit", "newWaypointGivenByPlayer")
    private val stats = setOf("maxturnspeed", "nanofactoryspeed", "nanorange", "targetheight", "selfregenrate",
        "shieldregen", "maxenergy", "energy", "mass", "maxattackrange", "maxhp", "maxshield", "movespeed", "shootdamagemultiplier", "damage",
        "shootdelaymultiplier", "firerate", "armour", "fogofwarsightrange", "hp", "shield")
    private val zeroRatio = Regex("""(?:0+(?:\.0+)?|\(0+(?:\.0+)?\))/(?:0+(?:\.0+)?|\(0+(?:\.0+)?\))""")
    private val assignment = Regex("""([0-9]*[\p{L}_][\p{L}_0-9]*(?:\[.+?\])?)\s*([+*/-]?\s*=(?!=))\s*(.+)""",RegexOption.DOT_MATCHES_ALL)

    fun read(reader: CoreUnitSectionReader, values: MutableMap<String, MutableMap<String, String>>,
             schema: CustomUnitSchema): ModActionSet? {
        if (reader.native && values["hiddenAction_"]?.isEmpty() == true) values.remove("hiddenAction_")
        if (reader.native) for ((section, row) in values) {
            if (!section.startsWith("action_") && !section.startsWith("hiddenAction_")) continue
            for ((key,prefix) in listOf("fireTurretXAtGround" to "turret_", "fireTurretXAtGround_withProjectile" to "projectile_")) {
                val name = row[key] ?: continue
                if (prefix+name !in values) values.keys.singleOrNull { it.equals(prefix+name,true) }?.let {
                    row[key] = it.removePrefix(prefix)
                }
            }
        }
        val stops = NativeCountermeasures(reader).translate()
        val sections = values.filterKeys { it.startsWith("action_") || it.startsWith("hiddenAction_") }
        val native = ContentPackReadSession.current()?.nativeMod == true
        val core = values["core"].orEmpty()
        val defaults = core.keys.any { it == "autoTriggerCheckRate" || it == "autoTriggerCooldownTime" }
        val dynamic = sections.filterValues { row ->
            // These structured sections are consumed atomically by the dedicated module and ordnance readers.
            if (!native && ("refundCredits" in row || "actionId" in row) &&
                row.keys.none { it in fields && it !in controlKeys && it !in legacy }) return@filterValues false
            native && row.keys.any(controlKeys::contains) ||
                "setBuilt" in row && "convertTo" !in row || "id" in row && "actionId" !in row ||
                row.keys.any { it in fields && it !in legacy } || "resourceAmount_setValue" in row && "convertTo" !in row ||
                defaults && "autoTrigger" in row ||
                native && ("isVisible" in row || "isActive" in row || "highPriorityQueue" in row || "takeResources" in row || "fireTurretXAtGround" in row || "autoTrigger" in row || "addResources" in row || "convertTo" in row || "sendMessageTo" in row) &&
                row.keys.all { it in fields }
        }
        if (!native && defaults && sections.values.none { "autoTrigger" in it })
            reader.invalid(ContentErrorCode.BAD_REFERENCE, "core", "autoTriggerCheckRate", reason = "Missing periodic action")
        val parser = Parser(core, schema)
        val rules = try {
            val rules = parser.rules(native)
            val selfRate = if (native && "selfBuildRate" in core && !reader.optionalBoolean("core","attachmentModule",false)) {
                if (core.getValue("selfBuildRate").endsWith('s')) reader.parseBuildRate("core","selfBuildRate")
                else reader.number("core","selfBuildRate").toFloat().also { require(it.isFinite()) }
            } else 0f
            val periodic = sections.values.any { "autoTrigger" in it }
            rules.copy(triggerDelay = if (periodic) parser.triggerDelay(native) else 0.0,
                baseDamage = reader.number("attack","shootDamageMultiplier",1.0),
                construction = rules.construction.copy(selfRate=selfRate))
        } catch (bad: IllegalArgumentException) {
            reader.invalid(ContentErrorCode.BAD_REFERENCE, "core", parser.field, core[parser.field], bad.message ?: "Invalid rules")
        }
        if (dynamic.isEmpty() && rules == ModRules()) return null
        val linked = sections.filter { (name, row) -> name in dynamic || row.keys.all(fields::contains) }.mapValues { (_, row) ->
            if ("autoTrigger" !in row || !defaults) row else row.toMutableMap().also {
                core["autoTriggerCheckRate"]?.let { rate -> it.putIfAbsent("autoTriggerCheckRate", rate) }
            }
        }
        val neverRecharges = native && listOf("energyMax","energyRegen").all { (core[it] ?: "0").toDoubleOrNull() == 0.0 } &&
            !reader.optionalBoolean("core","energyNeedsToRechargeToFull",false)
        val result = compile(schema, linked, rules, stops, neverRecharges) { section, field, message ->
            reader.invalid(ContentErrorCode.BAD_REFERENCE, section, field, values[section]?.get(field), message)
        }
        for (section in linked.keys) values.remove(section)
        return result
    }

    private val legacy = setOf("id", "tags", "setBuilt", "whenBuilding_cannotMove", "whenBuilding_rotateTo", "whenBuilding_rotateTo_orBackwards","resourceAmount_setValue", "highPriorityQueue", "takeResources", "takeResources_includeParent", "takeResources_discardCollected",
        "fireTurretXAtGround", "fireTurretXAtGround_withProjectile",
        "fireTurretXAtGround_onlyOverPassableTileOf", "text", "description", "text_zh", "description_zh", "autoTrigger", "convertTo", "addResources", "price", "buildSpeed",
        "isVisible", "isActive", "isLocked", "sendMessageTo", "sendMessageWithTags", "sendMessageWithData",
        "canPlayerCancel", "allowMultipleInQueue", "addActionCooldownTime")

    fun compile(schema: CustomUnitSchema, sections: Map<String, Map<String, String>>,
                rules: ModRules = ModRules(), stops: Map<String,String> = emptyMap(), neverRecharges: Boolean = false,
                invalid: (String, String, String) -> Nothing = { _, _, message -> throw IllegalArgumentException(message) }): ModActionSet {
        val actions = linkedMapOf<String, ModAction>()
        val session = ContentPackReadSession.current()?.takeIf { it.nativeMod }
        val labels = sections.keys.associateWith { section ->
            val name = section.substringAfter('_')
            if (session != null && section.startsWith("hiddenAction_") && "action_$name" in sections) {
                session.noteTranslation(section,sections.getValue(section).keys.firstOrNull().orEmpty(),
                    "Events on this hidden action run independently. Named calls resolve to the public action.")
                "@hidden/$name"
            } else name
        }
        val names = labels.values.toSet()
        val canonical = names.groupBy { it.lowercase() }
        for ((section, fieldsInSection) in sections) {
            val row = if (ContentPackReadSession.current()?.nativeMod == true) fieldsInSection.mapValues { (key, value) ->
                if (key !in actionLinks) value else value.split(',').joinToString(",") {
                    val id = it.trim()
                    if (id in names) id else canonical[id.lowercase()]?.singleOrNull() ?: id
                }
            } else fieldsInSection
            val name = labels.getValue(section)
            val parser = Parser(row, schema, section, neverRecharges)
            try {
                require(name.isNotBlank() && name !in actions) { "Duplicate or empty action $name" }
                for (key in row.keys) if (key !in fields) invalid(section, key, "Unsupported action effect")
                val action = parser.parse(name, section.startsWith("hiddenAction_"),stops[section])
                action.take?.let { take ->
                    for (target in take.each + take.any + take.none) if (target !in names)
                        invalid(section, "takeResources", "Unknown action $target")
                }
                for (target in action.direct + action.queued) if (target !in names) {
                    invalid(section, if (target in action.direct) "alsoTriggerAction" else "alsoQueueAction", "Unknown action $target")
                }
                action.waypoint?.let { wp ->
                    for (target in wp.success + wp.failure) if (target !in names)
                        invalid(section,"addWaypoint_type","Unknown callback $target")
                }
                for (target in action.control.start) if (target !in names)
                    invalid(section,"whenBuilding_triggerAction","Unknown action $target")
                actions[name] = action
            } catch (bad: IllegalArgumentException) {
                invalid(section, parser.field, bad.message ?: "Invalid action")
            }
        }
        val groups = actions.values.flatMap { listOf(it.name, it.control.id) + it.control.tags }.toSet()
        for ((section, _) in sections) {
            val control = actions.getValue(labels.getValue(section)).control
            for (target in control.cooldownTargets) if (target !in groups)
                invalid(section, "addActionCooldownApplyToActions", "Unknown action or group $target")
        }
        return ModActionSet(actions, rules)
    }

    private class Parser(val row: Map<String, String>, val schema: CustomUnitSchema, val section: String = "core",
                         val neverRecharges: Boolean = false) {
        private var guardedStat: String? = null
        var field = row.keys.firstOrNull().orEmpty()
        fun get(key: String): String? = row[key]?.also { field = key }
        fun flag(key: String, default: Boolean = false) = get(key)?.lowercase()?.toBooleanStrict() ?: default
        fun items(key: String) = get(key)?.let {
            if (ContentPackReadSession.current()?.nativeMod == true && key in optionalLists && it.trim(' ', ',').isEmpty()) emptyList()
            else split(if (key in optionalLists && ContentPackReadSession.current()?.nativeMod == true) it.trimEnd(',', ' ') else it,
                key == "spawnUnits" || key == "produceUnits" || key == "unitsSpawnedOnDeath")
        }.orEmpty()
        private fun List<String>.withoutNone() = filterNot { it.equals("NONE",true) }
        fun tags(key: String) = items(key).map { it.lowercase() }.toSet()
        fun node(raw: String, type: LogicType? = null, guard: String? = null): LogicNode {
            val text = raw.removePrefix("unitref ").trim()
            val parsed = LogicBooleanParser(text, schema, schema.global.keys, guard).parse()
            require(type == null || type == parsed.type) { "Expected $type" }
            return parsed
        }
        private fun caption(suffix: String): ActionCaption? {
            val key = "text$suffix"
            val value = row[key]?.takeIf { it.isNotBlank() }
            val label = value ?: row["description$suffix"]?.takeIf { row["text"].isNullOrBlank() }?.replace("\\n","\n")
                ?.trim()?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
            return try {
                ActionCaption.compile(label) { node(it) }
            } catch (_: IllegalArgumentException) {
                ContentPackReadSession.current()?.takeIf { it.nativeMod }?.noteTranslation(section,
                    if (value != null) key else "description$suffix", "Unsupported button caption. Using fallback title.")
                null
            }
        }

        private fun teamChange(): LogicNode? = listOfNotNull(
            expr("switchToTeam", LogicType.NUMBER),
            if (flag("switchToAggressiveTeam")) node("-2", LogicType.NUMBER) else null,
            if (flag("switchToNeutralTeam")) node("-1", LogicType.NUMBER) else null,
        ).also { require(it.size <= 1) }.singleOrNull()

        fun expr(key: String, type: LogicType = LogicType.BOOLEAN) = get(key)?.let {
            if (neverRecharges && key == "autoTrigger")
                LogicBooleanParser(it, schema, schema.global.keys, inactiveRecharge = section).parse().also { n -> require(n.type == type) }
            else node(it, type)
        }
        private fun protectsInstance(): Boolean {
            val session = ContentPackReadSession.current()?.takeIf { it.nativeMod } ?: return false
            val expected = mutableSetOf("maxhp=", "hp=", "maxshield=", "shield=", "armour+=")
            for (item in items("setUnitStats")) {
                val (key,op,raw) = assignment.matchEntire(item)?.destructured ?: return false
                val name = key.lowercase().let { if (it == "armor") "armour" else it }
                if (!expected.remove(name + op.filterNot(Char::isWhitespace))) return false
                val compact = raw.filterNot(Char::isWhitespace)
                if (!zeroRatio.matches(compact.removeSurrounding("(",")")) && !zeroRatio.matches(compact)) return false
            }
            if (expected.isNotEmpty()) return false
            session.noteGuardedStat(section,true)
            return true
        }

        fun assignments(key: String) = items(key).map {
            val (name, operator, raw) = requireNotNull(assignment.matchEntire(it)).destructured
            val op = operator.filterNot(Char::isWhitespace)
            val index = if ('[' !in name) null else {
                require(key == "setUnitMemory" || key == "updateUnitMemory")
                node(name.substringAfter('[').dropLast(1),LogicType.NUMBER)
            }
            val declared = name.substringBefore('[')
            val id = when {
                key == "setUnitStats" -> name.lowercase()
                ContentPackReadSession.current()?.nativeMod != true || declared in schema.memory || "$declared[]" in schema.memory -> declared
                else -> schema.memory.keys.singleOrNull { it.removeSuffix("[]").equals(declared,true) }?.removeSuffix("[]") ?: declared
            }
            if (key in setOf("setUnitMemory","updateUnitMemory") && index == null && "$id[]" in schema.memory &&
                op == "=" && raw.trim().equals("null",true))
                return@map ModAssignment(id,"clear",LogicNode.Constant(LogicType.UNIT,null))
            val type = when (key) {
                "setUnitStats" -> LogicType.NUMBER.also { require(id in stats) { "Unknown stat $id" } }
                "setUnitMemory", "updateUnitMemory" -> requireNotNull(schema.memory[if (index == null) id else "$id[]"]) { "Unknown memory $id" }
                else -> null
            }
            require(op == "=" || type == LogicType.NUMBER)
            val value = if (type == LogicType.STRING && raw.equals("null",true) &&
                ContentPackReadSession.current()?.nativeMod == true) LogicNode.Constant(LogicType.STRING,"")
            else node(raw,type,guardedStat.takeIf { key == "setUnitStats" })
            if (op == "/=" && (value as? LogicNode.Constant)?.value?.let { it == 0.0 } != false)
                ContentPackReadSession.current()?.takeIf { it.nativeMod }?.noteBoundedDivision(it)
            ModAssignment(id, op, value, index)
        }
        private fun unlimited(value: String,key: String): Boolean {
            if (value != "Infinity" && value != "+Infinity") return false
            val session = ContentPackReadSession.current()?.takeIf { it.nativeMod } ?: return false
            session.noteTranslation(section,key,"Explicit Infinity uses the available quantity or the resource limit, with 1000000000 for uncapped values.")
            return true
        }
        fun resources(key: String, drain: MutableSet<String>? = null): Map<String, Double> {
            val result = linkedMapOf<String, Double>()
            for (entry in items(key)) {
                val parts = entry.split('=', ':').map(String::trim)
                val id = if (parts.size == 1) "credits" else canonicalResource(parts.first())
                require(parts.size <= 2 && (id in standardResources || id in schema.local || id in schema.global)) { "Unknown resource $id" }
                val amount = if (drain != null && unlimited(parts.last(),key)) {
                    drain.add(id)
                    0.0
                } else parts.last().finite()
                if (id in result) {
                    val session = ContentPackReadSession.current()
                    require(key == "price" && session?.nativeMod == true)
                    session.noteTranslation(section,key,"Repeated resource price, using its last value")
                }
                require(key != "price" || amount >= 0 || ContentPackReadSession.current()?.nativeMod == true)
                require(id != "credits" || amount == amount.toLong().toDouble() && amount in -1e12..1e12)
                result[id] = amount
            }
            return result
        }
        private fun canonicalResource(name: String): String {
            if (name in standardResources || name in schema.local || name in schema.global ||
                ContentPackReadSession.current()?.nativeMod != true) return name
            return (schema.local.keys + schema.global.keys).singleOrNull { it.equals(name,true) } ?: name
        }

        fun changes(key: String, logic: Boolean = false) = items(key).flatMap { item ->
            val parts = item.split('=', ':', limit = 2).map(String::trim)
            val id = if (parts.size == 1) "credits" else canonicalResource(parts[0])
            val bit = id == "setFlag" || id == "unsetFlag"
            require(bit || id in schema.local || id in schema.global || id in standardResources) { "Unknown resource $id" }
            if (bit && '-' in parts.last()) {
                val range = parts.last().split('-',limit=2).map { it.trim().toInt() }
                require(range[0] in 0..31 && range[1] in range[0]..31)
                return@flatMap (range[0]..range[1]).map { ModAssignment(id,"=",LogicNode.Constant(LogicType.NUMBER,it.toDouble())) }
            }
            if (!bit && unlimited(parts.last(),key))
                return@flatMap listOf(ModAssignment(id,"fill",LogicNode.Constant(LogicType.NUMBER,1e9)))
            val value = if (logic && !bit) node(parts.last(), LogicType.NUMBER) else {
                val amount = parts.last().finite()
                if (bit) require(amount.toInt() in 0..31 && amount.toInt().toDouble() == amount)
                LogicNode.Constant(LogicType.NUMBER, amount)
            }
            listOf(ModAssignment(id, "=", value))
        }

        fun triggerDelay(native: Boolean): Double =
            get("autoTriggerCooldownTime")?.ticks()?.also { require(it >= 0.0) } ?: if (native) 60.0 else 0.0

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
                val spawn = spawn(it,schema)
                if (lastAttacker) spawn.copy(attacker = true) else spawn
            }
            val neutral = flag("createNeutral")
            return ModRules(memory, rate, generation, if (delay == 0.0) 1.0 else delay, expr("generation_active"), flag("generation_free"),
                flag("canNotBeDamaged"), flag("disableDeathOnZeroHp"), flag("disableAllUnitCollisions"),
                flag("ignoreInUnitCapCalculation"), flag("isUnrepairableUnit"), flag("canNotBeGivenOrdersByPlayer"),
                tags("canOnlyBeAttackedByUnitsWithTags"), neutral || aggressive, flag("stayNeutral"), flag("isBug"),
                flag("explodeOnDeath", true), spawns,
                get("fireTurretXAtSelfOnDeath")?.takeUnless { it.equals("NONE", true) }, aggressive, balances(), construction(), capture = flag("allowCaptureWhenNeutralByAI"))
        }

        private fun construction(): ConstructionRules {
            val aliases = items("altNames").filterNot { it.equals("NONE",true) }
            val sight = get("fogOfWarSightRangeWhileNotBuilt")?.toInt()?.also { require(it >= -1) }?.takeIf { it >= 0 }
            val spawn = get("onNewMapSpawn")?.lowercase()?.takeUnless { it == "none" }
            require(spawn == null || spawn in setOf("mapcenter_asneutral", "spawnpoint_eachactiveteam",
                "mapcenter_eachactiveteam", "emptyresourcepools_asneutral", "emptyoroccupiedresourcepools_asneutral"))
            return ConstructionRules(aliases, flag("dieOnConstruct"), flag("isLockedIfGameModeNoNuke"),
                get("extraBuildRangeWhenBuildingThis")?.finite() ?: 0.0, sight, flag("autoTriggerCheckWhileNotBuilt"), spawn)
        }

        private fun balances(): BalanceRules {
            fun held(key: String) = resources(key).also { entries ->
                require(entries.keys.all { it == "credits" || it in schema.local || it in schema.global })
            }
            fun positive(key: String, default: Double) = get(key)?.finite()?.also { require(it in 0.0..1e12) } ?: default
            val count = get("resourceMaxConcurrentReclaimingThis")?.toInt()?.also { require(it > 0) }
            return BalanceRules(held("borrowResourcesWhileAlive"),held("borrowResourcesWhileBuilt"),flag("startEnergyAtZero"),
                positive("resourceRate",1.0),tags("canReclaimResourcesOnlyWithTags"),
                positive("canReclaimResourcesNextSearchRange",0.0),positive("resourceReclaimMultiplier",1.0),count ?: Int.MAX_VALUE,
                tags("similarResourcesHaveTag"))
        }

        private fun resourceName(key: String) = canonicalResource(requireNotNull(get(key))).also {
            require(it in standardResources || it in schema.local || it in schema.global) { "Unknown resource $it" }
        }

        private fun amount(): List<ModAssignment> {
            if (row.keys.none { it.startsWith("resourceAmount") }) return emptyList()
            val resource = resourceName("resourceAmount")
            val number = LogicType.NUMBER
            val other = if ("resourceAmount_addOtherResource" in row) resourceName("resourceAmount_addOtherResource") else null
            val value = get("resourceAmount_setValue")?.let { LogicNode.Constant(number,it.finite()) }
                ?: LogicNode.Property(number,null,"resource",resource).also { require(other != null) }
            val result = if (other == null) value else LogicNode.Operation(number,"+",value,LogicNode.Property(number,null,"resource",other))
            return listOf(ModAssignment(resource,"=",result))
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

        fun take(hidden: Boolean, condition: LogicNode?): ModTake? {
            if (row.keys.none { it == "takeResources" || it.startsWith("takeResources_") }) return null
            val radius = get("takeResources_includeUnitsWithinRange")?.let {
                if (unlimited(it,"takeResources_includeUnitsWithinRange")) 1e9 else it.finite()
            }?.also { require(it >= 0) }?.coerceAtMost(1e9)
            val team = get("takeResources_includeUnitsWithinRange_team")?.lowercase() ?: "own"
            require(team in setOf("own", "ally", "allied", "allynotown", "enemy", "any", "neutral", "notown"))
            val ref = expr("takeResources_includeReference", LogicType.UNIT)
            val parent = flag("takeResources_includeParent")
            val passengers = flag("takeResources_includeUnitsInTransport")
            require(radius != null || ref != null || parent || passengers)
            val search = flag("takeResources_searchOnly")
            val drain = mutableSetOf<String>()
            val restore = hidden && ContentPackReadSession.current()?.nativeMod == true &&
                row["takeResources"]?.filterNot(Char::isWhitespace) in setOf("hp=-NaN","hp:-NaN") &&
                condition is LogicNode.Operation && condition.op == "==" &&
                (condition.left as? LogicNode.Call)?.let { call ->
                    call.key == "substring" && (call.args.first() as? LogicNode.Call)?.let { text ->
                        text.key == "unitText" && (text.args.first() as? LogicNode.Property)?.key == "thisactiontarget"
                    } == true
                } == true && condition.right is LogicNode.Constant && condition.right.type == LogicType.STRING &&
                (ref as? LogicNode.Property)?.key == "thisactiontarget" && ref.receiver == null &&
                radius == null && !passengers && !parent && !search && flag("takeResources_discardCollected") &&
                !flag("takeResources_keepResourcesOnTarget") && !flag("takeResources_excludeUnitsWithoutAllResources",true) &&
                !flag("takeResources_directTransferStoppingAtZero")
            val amount = if (restore) {
                ContentPackReadSession.current()?.noteTranslation(section,"takeResources",
                    "Guarded negative health withdrawal restores the referenced unit to its current health limit.")
                emptyMap()
            } else resources("takeResources",drain)
            require(!search || amount.isEmpty() || ContentPackReadSession.current()?.nativeMod == true &&
                drain.isEmpty() && amount.values.all { it == 0.0 })
            val partial = flag("takeResources_directTransferStoppingAtZero")
            return ModTake(if (search) emptyMap() else amount, radius, team, tags("takeResources_excludeUnitsWithoutTags"), ref,
                get("takeResources_maxUnits")?.toInt()?.also { require(it > 0) } ?: if (search) 100 else 1,
                items("takeResources_triggerActionForEach"), search, flag("takeResources_saveFirstUnitToCustomTarget1"),
                flag("takeResources_saveFirstUnitToCustomTarget2"), parent, passengers, flag("takeResources_discardCollected"),
                flag("takeResources_keepResourcesOnTarget"), flag("takeResources_excludeUnitsWithoutAllResources", !partial),
                partial, resources("takeResources_excludeUnitsWithTheseResources"),
                expr("takeResources_excludeUnitsWithoutCustomTarget1EqualTo", LogicType.UNIT),
                items("takeResources_triggerActionIfAnyCollected"), items("takeResources_triggerActionIfNoneCollected"),drain,restore)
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
                val modifiers = row.keys.filter { it.startsWith("fireTurretXAtGround_") }
                if (modifiers.isNotEmpty()) {
                    require(ContentPackReadSession.current()?.nativeMod == true && modifiers == listOf("fireTurretXAtGround_withOffset"))
                    require(items(modifiers.single()).map { it.finite() }.size == 2)
                    ContentPackReadSession.current()?.noteTranslation(section,modifiers.single(),"Offset without a launch has no effect.")
                }
                return null
            }
            val offset = items("fireTurretXAtGround_withOffset")
            require(offset.isEmpty() || offset.size == 2)
            return ModFire(turret, if (offset.isEmpty()) null else offset[0].finite() to offset[1].finite(),
                expr("fireTurretXAtGround_withTarget", LogicType.UNIT), get("fireTurretXAtGround_withProjectile"),
                get("fireTurretXAtGround_count")?.toInt()?.also { require(it in 1..10000 || it == 0 && ContentPackReadSession.current()?.nativeMod == true) } ?: 1,
                get("fireTurretXAtGround_onlyOverPassableTileOf")?.let { MovementType.valueOf(it.uppercase()) })
        }

        fun filters() = items("autoTriggerOnEvent").withoutNone().map {
            val (name, args) = descriptor(it)
            val kind = requireNotNull(events.singleOrNull { event -> event.equals(name,true) }) { "Unknown event $name" }
            val key = when (kind) {
                "newMessage","tookDamage" -> "withTag"
                "queueItemCancelled","queueItemAdded","queuedUnitFinished" -> "withActionTag"
                else -> null
            }
            require(args.keys.all { arg -> arg == key })
            ModEventFilter(kind, key?.let(args::get)?.lowercase(), get("autoTriggerOnEventRecursionLimit")?.toInt()?.also { n ->
                require(n in 0..32)
            } ?: 8)
        }
        fun waypoint(): ModWaypoint? {
            val kind = get("addWaypoint_type")?.lowercase()
            if (kind == null) {
                require(row.keys.none { it.startsWith("addWaypoint_") })
                return null
            }
            require(kind in setOf("move", "attackmove", "guard", "patrol", "attack", "follow", "loadinto",
                "loadup", "touchtarget", "build", "repair", "reclaim"))
            val target = expr("addWaypoint_target_fromReference", LogicType.UNIT)
                ?: expr("addWaypoint_position_fromReference", LogicType.UNIT)
            val type = get("addWaypoint_unitType")
            require(kind != "build" || !type.isNullOrBlank())
            val pick = row.keys.any { it.startsWith("addWaypoint_target_randomUnit_") }
            val nearest = row.keys.any { it.startsWith("addWaypoint_target_nearestUnit_") }
            val search = if (!pick && !nearest || target != null) null else {
                val prefix = if (pick) "addWaypoint_target_randomUnit_" else "addWaypoint_target_nearestUnit_"
                val range = get(prefix+"maxRange")?.let { if (unlimited(it,prefix+"maxRange")) 1e9 else it.finite() } ?: 10000.0
                val team = get(prefix+"team")?.lowercase() ?: "own"
                require(range >= 0 && team in setOf("own","ally","allied","allynotown","enemy","any","neutral","notown"))
                WaypointSearch(pick, range, team, tags(prefix+"tagged").ifEmpty { tags("addWaypoint_target_nearestUnit_tagged") })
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
            require(listOf(target != null || search != null, point, offset.isNotEmpty()).count { it } == 1)
            require(!relative || "addWaypoint_position_offsetFromSelf" !in row)
            require(offset.isEmpty() || offset.size == 2)
            require(target != null || search != null || kind in setOf("move", "attackmove", "patrol", "build"))
            return ModWaypoint(kind, target, offset.firstOrNull()?.finite() ?: 0.0, offset.lastOrNull()?.finite() ?: 0.0,
                relative, flag("addWaypoint_prepend"), point, random, get("addWaypoint_maxTime")?.ticks()?.also { require(it >= 0.0) },
                type, flag("addWaypoint_target_mapMustBeReachable"), search,
                items("addWaypoint_triggerActionIfFailed"), items("addWaypoint_triggerActionIfMatched"))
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
                mount(value,schema,false)
            }
            val force = enabled("forceUnloadTransportNow")
            require("deleteNumUnitsFromTransport_onlyWithTags" !in row || "deleteNumUnitsFromTransport" in row)
            val slot = get("forceUnloadTransportNow_onlyOnSlot")?.takeUnless { it == "IGNORE" }?.toInt()
            require(slot == null || force && slot >= 0)
            return MountChange(selected,additions,count("attachments_deleteNumUnits"),enabled("attachments_disconnect"),
                enabled("attachments_unload"),enabled("disconnectFromParent"),force,slot,enabled("startUnloadingTransport"),
                count("deleteNumUnitsFromTransport"),tags("deleteNumUnitsFromTransport_onlyWithTags"))
        }

        private fun control(name: String): OrderControl {
            val clear = flag("removeAllQueuedItemsWithoutRefund")
            val refund = flag("refundAllQueuedItems")
            require(!clear || !refund)
            val offset = items("offsetSelfAbsolute").map { it.finite() }
            require(offset.isEmpty() || offset.size in 2..3)
            val all = (get("addAllActionCooldownsFor") ?: get("addAllActionCooldownsTime"))?.ticks() ?: 0.0
            require(all >= 0.0)
            return OrderControl(get("id")?.also { require(it.isNotBlank()) } ?: name, tags("tags"),
                items("addActionCooldownApplyToActions"), all, items("whenBuilding_triggerAction"),
                flag("whenBuilding_cannotMove"), get("whenBuilding_rotateTo")?.finite(),
                flag("whenBuilding_rotateTo_aimAtActionTarget"), flag("whenBuilding_rotateTo_waitTillRotated"),
                get("whenBuilding_rotateTo_rotateTurretX"), flag("whenBuilding_rotateTo_orBackwards"),
                flag("buildSpeed_ignoreFactorySpeedModifiers"), clear, refund,
                get("setBuilt")?.finite()?.also { require(it in 0.0..1.0) }?.toFloat(), flag("isLockedIfGameModeNoNuke"),
                flag("resetToDefaultTags"), expr("setCustomTarget1",LogicType.UNIT), expr("setCustomTarget2",LogicType.UNIT),
                expr("alsoTriggerOrQueueActionWithTarget",LogicType.UNIT), offset, items("shrinkArrays").onEach {
                    require("$it[]" in schema.memory) { "Unknown array $it" }
                })
        }

        fun parse(name: String, hidden: Boolean, stop: String?): ModAction {
            val rate = when (get("autoTriggerCheckRate")) {
                null, "everyFrame" -> 1
                "every4Frames" -> 4
                "every8Frames" -> 8
                else -> throw IllegalArgumentException("Invalid check rate")
            }
            val delay = (get("addActionCooldownFor") ?: get("addActionCooldownTime"))?.ticks() ?: 0.0
            val build = get("buildSpeed")?.let {
                if (it.endsWith('s')) it.ticks() else {
                    val speed = it.finite()
                    when {
                        speed == 0.0 && ContentPackReadSession.current()?.nativeMod == true -> 0.0
                        speed == -1.0 && ContentPackReadSession.current()?.nativeMod == true -> 1.0
                        else -> 1.0 / speed
                    }
                }
            } ?: 1.0
            require(delay >= 0 && build.isFinite() && build >= 0)
            val message = expr("sendMessageTo", LogicType.UNIT)
            require("autoTriggerCheckRate" !in row || "autoTrigger" in row)
            require("autoTriggerOnEventRecursionLimit" !in row || "autoTriggerOnEvent" in row)
            require("alsoTriggerAction" in row || "alsoTriggerActionRepeat" !in row && "alsoTriggerActionCondition" !in row)
            val session = ContentPackReadSession.current()?.takeIf { it.nativeMod }
            if ("convertTo" !in row) for (key in listOf("convertTo_keepCurrentFields","convertTo_keepCurrentTags")) {
                if (key in row) requireNotNull(session).noteTranslation(section,key,"No conversion, current state retained")
            }
            require(message != null || "sendMessageWithTags" !in row && "sendMessageWithData" !in row)
            val keep = get("convertTo_keepCurrentFields")?.let { tags("convertTo_keepCurrentFields") }
            require(keep == null || keep.all { it in stats })
            val temporaryKeep = get("whenBuilding_temporarilyConvertTo_keepFields")?.let {
                tags("whenBuilding_temporarilyConvertTo_keepFields").also { fields ->
                    require(fields.all { it in stats })
                    if (get("whenBuilding_temporarilyConvertTo") == null)
                        requireNotNull(session).noteTranslation(section,"whenBuilding_temporarilyConvertTo_keepFields",
                            "No temporary form, current state retained")
                }
            }
            val trigger = expr("autoTrigger")?.let { LogicBoolean.guardRatios(it, section, schema) }
            val condition = expr("requireConditional")
            if (listOfNotNull(trigger,condition).any { it !is LogicNode.Constant }) guardedStat = section
            val protection = hidden && guardedStat != null && protectsInstance()
            return ModAction(name, hidden, trigger, rate, delay, filters(), condition,
                expr("isActive"), expr("isLocked"), expr("isVisible"), items("alsoTriggerAction").withoutNone(), items("alsoQueueAction").withoutNone(),
                expr("alsoTriggerActionCondition"), expr("alsoTriggerActionRepeat", LogicType.NUMBER), build, message,
                tags("sendMessageWithTags"), assignments("sendMessageWithData"), assignments("setUnitMemory"),
                if (protection) emptyList() else assignments("setUnitStats"), flag("resetUnitStats"), tags("temporarilyAddTags"), tags("temporarilyRemoveTags"),
                tags("addGlobalTeamTags"), tags("removeGlobalTeamTags"), resources("price"), changes("addResources"),
                (items("spawnUnits") + items("produceUnits")).withoutNone().map { spawn(it,schema) }, waypoint(), flag("clearAllWaypoints"),
                flag("clearActiveWaypoint"), flag("deleteSelf"), get("convertTo")?.takeUnless { it.equals("none",true) }, flag("convertTo_keepCurrentTags", true),
                keep, flag("canPlayerCancel", true), flag("allowMultipleInQueue", true),
                amount() + changes("setResourcesWithLogic", true), changes("addResourcesWithLogic", true) +
                    get("addEnergy")?.let { listOf(ModAssignment("energy", "=", node(it, LogicType.NUMBER))) }.orEmpty(),
                take(hidden,condition), expr("resetCustomTimer"), flag("onlyOneUnitAtATime"), get("whenBuilding_temporarilyConvertTo"),
                locks(), expr("alsoTriggerOrQueueActionConditional"), expr("teleportTo", LogicType.UNIT),
                teamChange(), fire(), caption(""), caption("_zh"),
                expr("setBodyRotation",LogicType.NUMBER), expr("setHeight",LogicType.NUMBER), flag("highPriorityQueue"),mounts(),
                resources("streamingCost").also { cost -> require(cost.values.all { it >= 0 }) },
                changes("addResourcesScaledByAIHandicaps"), exchange(), control(name), protection,stop,
                get("guiBuildUnit")?.takeUnless { it.equals("none",true) }?.also {
                    require(it.isNotBlank() && get("convertTo") == null && fire()?.manual != true)
                }, temporaryKeep)
        }
    }

    private fun String.finite() = toDouble().also { require(it.isFinite()) }
    private fun String.ticks() = (if (endsWith('s')) dropLast(1).finite() * 60 else finite()).also { require(it.isFinite()) }

    fun mount(value: String, schema: CustomUnitSchema, initial: Boolean): MountAddition {
        val args = descriptor(value).second
        require(args.keys.all {
            it.equals("addResources",true) || it.equals("aggressiveTeam",true) ||
                !initial && it.lowercase() in setOf("spawnsource","offsetheight","offsetdir")
        }) { "Unsupported attachment argument" }
        val spawn = spawn(value,schema)
        require(!initial || spawn.count == 1)
        require(spawn.rewards.all { (key,v) -> key != "hp" || v >= 0 })
        return MountAddition(spawn.type, spawn.count, spawn.rewards, spawn.origin, spawn.height, spawn.dir,
            spawn.owner == "neutral_hostile")
    }

    fun payload(raw: String, schema: CustomUnitSchema) = split(raw,true)
        .filterNot { it.equals("NONE",true) }.map { spawn(it,schema) }

    private fun spawn(raw: String, schema: CustomUnitSchema): ModSpawn {
        val (id, args) = descriptor(raw)
        val type = id.substringBefore('*').trim()
        val count = id.substringAfter('*', "1").trim().toInt()
        require(type.isNotBlank() && count in 1..10000)
        val options = linkedMapOf<String, String>()
        for ((key, value) in args) require(options.put(key.lowercase(), value) == null) { "Duplicate spawn parameter $key" }
        fun number(key: String, default: Double = 0.0) = options.remove(key.lowercase())?.finite() ?: default
        fun flag(key: String) = options.remove(key.lowercase())?.lowercase()?.toBooleanStrict() ?: false
        val chance = number("spawnChance", 1.0).let {
            if (ContentPackReadSession.current()?.nativeMod == true) it.coerceAtMost(1.0) else it
        }
        val random = number("offsetRandomXY")
        val copy = options.remove("copywaypointsfrom")?.also { require(it.equals("self",true)) }
        val limit = options.remove("maxspawnlimit")?.toInt()?.also { require(it >= 0) } ?: Int.MAX_VALUE
        val origin = options.remove("spawnsource")?.let { LogicBoolean.compile(it,schema,LogicType.UNIT) }
        val owner = if (flag("aggressiveTeam")) "neutral_hostile" else options.remove("team")
        val rewards = linkedMapOf<String,Double>()
        for (entry in options.remove("addresources")?.split('|').orEmpty()) {
            val pieces = entry.split(':','=').map(String::trim)
            require(pieces.size == 2 && pieces.first().isNotEmpty())
            val key = pieces.first()
            require(!key.startsWith("@"))
            if (key in setOf("setFlag","unsetFlag") && '-' in pieces.last()) {
                val bits = pieces.last().split('-',limit=2).map { it.trim().toInt() }
                require(bits[0] in 0..31 && bits[1] in bits[0]..31)
                val mask = (bits[0]..bits[1]).fold(0) { value,bit -> value or (1 shl bit) }
                require(rewards.put("@$key",mask.toDouble()) == null)
            } else {
                if (key in setOf("setFlag","unsetFlag")) require(pieces.last().toInt() in 0..31)
                require(rewards.put(key,pieces.last().finite()) == null)
            }
        }
        val spawn = ModSpawn(type, count, chance, flag("alwayStartDirAtZero"), number("offsetX"), number("offsetY"),
            number("offsetDir"), number("offsetRandomX", random), number("offsetRandomY", random), number("offsetRandomDir"),
            flag("neutralTeam"), flag("setToTeamOfLastAttacker"), owner, flag("relativeOffset"),
            number("offsetHeight"),limit,rewards,copy != null,origin,flag("gridAlign"),flag("skipIfOverlapping"),
            options.remove("transportedunitstotransfer")?.toInt()?.also { require(it in 0..10000) } ?: 0)
        require(options.isEmpty() && chance in 0.0..1.0 && listOf(spawn.neutral, spawn.attacker, spawn.owner != null).count { it } <= 1)
        return spawn
    }

    fun descriptor(raw: String, repeated: ((String, String) -> Unit)? = null): Pair<String, Map<String, String>> {
        if ('(' !in raw) return raw to emptyMap()
        require(raw.endsWith(')'))
        val options = linkedMapOf<String, String>()
        val body = raw.substringAfter('(').dropLast(1)
        if (body.isBlank()) return raw.substringBefore('(').trim() to emptyMap()
        for (item in split(body)) {
            val parts = item.split('=', limit = 2)
            require(parts.size == 2)
            val key = parts[0].trim()
            val previous = options.put(key, parts[1].trim().trim('\'', '"'))
            if (previous != null) requireNotNull(repeated) { "Duplicate $key" }(key,previous)
        }
        return raw.substringBefore('(').trim() to options
    }

    fun split(raw: String, unitList: Boolean = false): List<String> {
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
        if (unitList && ContentPackReadSession.current()?.nativeMod == true) parts.removeAll { it.isEmpty() }
        require(quote == null && depth == 0 && parts.isNotEmpty() && parts.none { it.isEmpty() })
        return parts
    }
}

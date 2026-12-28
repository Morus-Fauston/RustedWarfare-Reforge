package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.LogicType.*
import com.rustedwarfare.reforge.core.content.internal.ContentPackReadSession
import com.rustedwarfare.reforge.core.content.internal.iniQuotient

internal class LogicBooleanParser(
    private val source: String,
    private val schema: CustomUnitSchema,
    private val globals: Set<String>,
    private val guardedStat: String? = null,
    private val inactiveRecharge: String? = null,
) {
    private val native = ContentPackReadSession.current()?.takeIf { it.nativeMod }
    private val tokens = ArrayList<String>()
    private var index = 0
    private var depth = 0
    private var unreachable = false

    init {
        require(source.length <= 8192)
        val expression = tagCall.replace(source.trim().let {
            if (it.startsWith("if",true) && it.getOrNull(2)?.isWhitespace() == true) it.drop(2).trimStart() else it
        }) { call ->
            val value = call.groupValues[1].trim('\'', '"')
            require(value.isNotBlank() && '\'' !in value)
            "tags(includes='@team/$value')"
        }
        var cursor = 0
        while (cursor < expression.length) {
            if (expression[cursor].isWhitespace()) { cursor++; continue }
            val token = requireNotNull(lexeme.matchAt(expression, cursor)) { "Invalid token at $cursor" }
            tokens.add(token.value)
            require(tokens.size <= 512) { "Expression too long" }
            cursor = token.range.last + 1
        }
    }

    private fun peek() = tokens.getOrNull(index)?.lowercase()
    private fun next() = requireNotNull(tokens.getOrNull(index++)) { "Unexpected end of expression" }
    private fun take(s: String): Boolean {
        if (peek() != s) return false
        index++
        return true
    }

    fun parse(): LogicNode = expression(0).also { require(index == tokens.size) { "Unexpected token ${peek()}" } }

    private fun expression(minimum: Int): LogicNode {
        require(++depth <= 48) { "Expression nesting too deep" }
        var result = primary()
        while (true) {
            val op = peek() ?: break
            val rank = precedence[op] ?: break
            if (rank < minimum) break
            index++
            val inherited = unreachable
            val inactive = inactiveRecharge != null && (op == "and" || op == "&&") &&
                result is LogicNode.Property && result.key == "isenergyrecharging" &&
                (result.receiver == null || (result.receiver as? LogicNode.Property)?.key == "self")
            unreachable = inherited || inactive
            var right = expression(rank + 1)
            unreachable = inherited
            if (native != null && (op == "==" || op == "!=")) {
                if (result.type == STRING && right is LogicNode.Constant && right.value == null) right = LogicNode.Constant(STRING,"")
                if (right.type == STRING && result is LogicNode.Constant && result.value == null) result = LogicNode.Constant(STRING,"")
            }
            if (native != null && rank == 3 && op == peek() && result.type == NUMBER) {
                val values = mutableListOf(result,right)
                while (take(op)) values.add(expression(rank + 1))
                require(values.all { it.type == NUMBER }) { "Comparison chain requires numbers" }
                result = LogicNode.Call(BOOLEAN,"chain$op",values,null)
                continue
            }
            require(result.type == right.type) { "Mixed operand types for $op" }
            if (native != null && op == "+" && result.type == STRING) {
                result = LogicNode.Operation(STRING, op, result, right)
                continue
            }
            val type = when (op) {
                "and", "or", "&&", "||" -> BOOLEAN.also { require(result.type == BOOLEAN) }
                "==", "!=" -> BOOLEAN
                ">", ">=", "<", "<=" -> BOOLEAN.also { require(result.type == NUMBER) }
                else -> NUMBER.also { require(result.type == NUMBER) }
            }
            result = if (inactive) LogicNode.Constant(BOOLEAN, false)
                else if (native != null && type == NUMBER) arithmetic(op, result, right)
                else if (native != null && result is LogicNode.Constant && right is LogicNode.Constant)
                    comparison(op, result.value, right.value)
                else LogicNode.Operation(type, op, result, right)
        }
        depth--
        return result
    }

    private fun comparison(op: String, a: Any?, b: Any?): LogicNode {
        val same = if (a is Double && b is Double) a == b else a == b
        val result = when (op) {
            "==" -> same
            "!=" -> !same
            "and", "&&" -> a as Boolean && b as Boolean
            "or", "||" -> a as Boolean || b as Boolean
            ">" -> (a as Double) > (b as Double)
            "<" -> (a as Double) < (b as Double)
            ">=" -> (a as Double) >= (b as Double)
            else -> (a as Double) <= (b as Double)
        }
        return LogicNode.Constant(BOOLEAN, result)
    }

    private fun arithmetic(op: String, left: LogicNode, right: LogicNode): LogicNode {
        val a = (left as? LogicNode.Constant)?.value as? Double
        val b = (right as? LogicNode.Constant)?.value as? Double
        if (op == "/" && (b == null || b == 0.0)) {
            if (unreachable && a == 0.0 && b == 0.0) {
                native?.noteTranslation(checkNotNull(inactiveRecharge), "autoTrigger",
                    "Unreachable time-to-full calculation on a unit without an energy recharge cycle.")
                return LogicNode.Operation(NUMBER, "ini/", left, right)
            }
            if (native != null && guardedStat != null && (a == null || a == 0.0)) {
                native.noteGuardedStat(guardedStat)
                return LogicNode.Operation(NUMBER,"ini/",left,right)
            }
            native?.noteBoundedDivision(source)
        }
        if (a == null || b == null) return LogicNode.Operation(NUMBER, if (op == "/") "ini/" else op, left, right)
        val value = when (op) {
            "/" -> iniQuotient(a, b)
            "*" -> a * b
            "+" -> a + b
            "-" -> a - b
            else -> a % b
        }
        require(value.isFinite()) { "Non-finite arithmetic result" }
        return LogicNode.Constant(NUMBER, value)
    }

    private fun primary(): LogicNode {
        val raw = next()
        val token = raw.lowercase()
        var node = when {
            token == "(" -> expression(0).also { require(take(")")) }
            token == "true" || token == "false" -> LogicNode.Constant(BOOLEAN, token == "true")
            token == "null" || token == "nullunit" -> LogicNode.Constant(UNIT, null)
            token == "not" || token == "!" -> {
                val operand = expression(6).also { require(it.type == BOOLEAN) }
                if (native != null && operand is LogicNode.Constant) LogicNode.Constant(BOOLEAN, operand.value != true)
                else LogicNode.Operation(BOOLEAN, "!", operand)
            }
            token == "-" || token == "+" -> {
                val operand = expression(6).also { require(it.type == NUMBER) }
                if (operand is LogicNode.Constant)
                    LogicNode.Constant(NUMBER, if (token == "-") -(operand.value as Double) else operand.value)
                else LogicNode.Operation(NUMBER, token, operand)
            }
            raw[0] == '\'' || raw[0] == '"' -> LogicNode.Constant(STRING, unquote(raw))
            raw.toDoubleOrNull() != null -> LogicNode.Constant(NUMBER, raw.toDouble().also { require(it.isFinite()) })
            else -> property(null, token)
        }
        while (take(".")) {
            require(node.type == UNIT)
            node = property(node, next().lowercase())
        }
        return node
    }

    private fun property(receiver: LogicNode?, field: String): LogicNode {
        val key = if (native == null) field else when (field) {
            "gound", "ground" -> "isatgroundheight"
            "inwater" -> "isinwater"
            "underwater" -> "isunderwater"
            "maxspeed" -> "isattopspeed"
            "thisactionindex" -> "index"
            "nounitinteam" -> "numberofunitsinteam"
            "z" -> "height"
            else -> field
        }
        if (key in setOf("createmarker","getoffsetabsolute","getoffsetrelative","getasmarker")) return marker(receiver,key)
        if (key in functions) return function(receiver, key)
        if (key == "game") {
            require(receiver == null && take("."))
            val member = next().lowercase()
            require(member in setOf("nukesenabled","mapwidth","mapheight"))
            return property(null, member)
        }
        if (key == "resource" && peek() == "." || key == "global_resource" || key == "memory") {
            require(take("."))
            val name = next()
            if (key == "memory" && "$name[]" in schema.memory) {
                val element = schema.memory.getValue("$name[]")
                val label = LogicNode.Constant(STRING,name)
                val bracket = take("[")
                if (!bracket) {
                    require(take("."))
                    if (take("size") || take("length")) return LogicNode.Call(NUMBER,"arraySize",listOf(label),receiver)
                    if (take("contains")) {
                        require(take("("))
                        val value = expression(0)
                        require(value.type == element && take(")"))
                        return LogicNode.Call(BOOLEAN,"arrayContains",listOf(label,value),receiver)
                    }
                    require(take("get") && take("("))
                }
                val offset = expression(0)
                require(offset.type == NUMBER && take(if (bracket) "]" else ")"))
                return LogicNode.Call(element,"arrayCell",listOf(label,offset),receiver)
            }
            val type = when (key) {
                "memory" -> requireNotNull(schema.memory[name]) { "Unknown memory field $name" }
                "resource" -> NUMBER.also { require(known(name)) { "Unknown local resource $name" } }
                else -> NUMBER.also { require(name in globals) { "Unknown global resource $name" } }
            }
            return LogicNode.Property(type, receiver, key, name)
        }
        if (key == "hasflag") {
            require(take("("))
            if (take("id")) require(take("="))
            val id = expression(0)
            require(id.type == NUMBER && take(")"))
            if (id is LogicNode.Constant) require((id.value as Double) in 0.0..31.0 && id.value % 1.0 == 0.0)
            return LogicNode.Call(BOOLEAN,key,listOf(id),receiver)
        }
        val supplied = arguments(key).mapValues { (arg, value) ->
            if (native == null || key != "resource" || arg != "type" || known(value)) value
            else (schema.local.keys + globals + standardResources).singleOrNull { it.equals(value,true) } ?: value
        }
        val args = if (native != null && field == "nounitinteam") {
            require(supplied.keys.none { it in comparisons })
            supplied + ("equalto" to "0")
        } else supplied
        val allowed = when (key) {
            "nearestunit", "globalsearchforfirstunit" -> setOf("withinrange", "withtag", "relation", "withouttag")
            in searches -> setOf("withtag", "withinrange", "incompletebuildings", "factoryqueue", "aggressiveteam") + comparisons
            "isresourcelargerthan" -> setOf("source","comparetarget","bymorethan")
            "hasresources" -> args.keys
            "hastakendamage" -> comparisons
            "hasparent" -> setOf("withtag")
            "attachment" -> setOf("slot","withtag")
            "isammoempty", "isenergyempty" -> setOf("empty")
            "queuesize" -> comparisons + setOf("withtag", "withactiontag")
            "resource" -> comparisons + "type"
            "tags", "hastags", "transportingunitwithtags" -> setOf("includes")
            "transporting" -> setOf("slot")
            "numberofattachedunits" -> comparisons + setOf("slot", "withtag")
            "hasactivewaypoint", "isoverpassabletile" -> setOf("type")
            "transportingcount" -> comparisons + "withtag"
            in quantities -> comparisons
            else -> emptySet()
        }
        require(args.keys.all { it in allowed }) { "Invalid arguments to $key" }
        for ((name, value) in args) when {
            key == "isresourcelargerthan" && name != "bymorethan" -> require(known(value)) { "Unknown resource $value" }
            key == "hasresources" -> require(known(name) && value.toDouble().isFinite())
            name == "slot" && key == "attachment" -> require(value.isNotBlank())
            name == "slot" -> require(value.toInt() >= 0)
            name == "relation" -> require(value.lowercase() in relations)
            name in setOf("includes", "withtag", "withactiontag", "withouttag", "type") -> require(value.isNotBlank())
            name in setOf("empty", "full", "incompletebuildings", "factoryqueue", "aggressiveteam") ->
                require(value.lowercase().toBooleanStrictOrNull() != null)
            else -> require(value.toDouble().isFinite() && (name != "withinrange" || value.toDouble() >= 0.0))
        }
        when (key) {
            "resource" -> require(known(requireNotNull(args["type"]))) { "Unknown resource ${args["type"]}" }
            "tags", "hastags", "transportingunitwithtags" -> require("includes" in args)
            "isresourcelargerthan" -> require("source" in args && "comparetarget" in args)
            "hasresources" -> require(args.isNotEmpty())
            "isoverpassabletile" -> args["type"]?.takeUnless { it.equals("building",true) }?.let { MovementType.valueOf(it.uppercase()) }
        }
        val type = when (key) {
            "teamname", "playername" -> STRING
            "self", "parent", "transporting", "attachment", "attacking", "customtarget1", "customtarget2", "nearestunit", "globalsearchforfirstunit",
            "eventsource", "lastdamagedby", "thisactiontarget", "activewaypointtarget" -> UNIT
            "isonneutralteam", "isattopspeed", "isunderwater", "isinwater", "isoverwater", "overwater", "isflying", "flying", "ismoving", "hastakendamage", "tags", "completed",
            "teamdefeatedtech", "teamwipedout", "teamvictory", "istransportunloading", "isreversing", "isinmap", "isoveropenland", "isoverclift", "isovercliff", "isatgroundheight",
            "isresourcelargerthan", "isammoempty", "isenergyrecharging", "transportingunitwithtags", "hasresources", "isenergyfull", "isenergyempty", "hastags", "hasunitinteam", "iscontrolledbyai",
            "nukesenabled", "hasparent", "hasactivewaypoint", "isattacking", "isoverliquid", "isoverpassabletile" -> BOOLEAN
            in quantities, in searches -> if (args.keys.any { it in comparisons }) BOOLEAN else NUMBER
            else -> throw IllegalArgumentException("Unknown unit field $key")
        }
        return LogicNode.Property(type, receiver, key, args = args)
    }

    private fun known(name: String) = name in schema.local || name in globals || name in standardResources

    private fun arguments(function: String): Map<String, String> {
        if (!take("(") || take(")")) return emptyMap()
        val result = linkedMapOf<String, String>()
        do {
            val raw = next()
            val name: String
            val value: String
            if (take("=")) {
                name = when (function) {
                    "hasresources" -> raw
                    "timealive", "customtimer", "lastconverted", "hastakendamage" -> when (val arg = raw.lowercase()) {
                        "laterthanseconds" -> "greaterthan"
                        "withinseconds" -> "lessthan"
                        else -> arg
                    }
                    else -> raw.lowercase()
                }
                value = (if (take("-")) "-" else "") + unquote(next())
            } else {
                name = when (function) {
                    "tags", "hastags", "transportingunitwithtags" -> "includes"
                    "hasresources" -> "credits"
                    "transporting" -> "slot"
                    "resource", "hasactivewaypoint", "isoverpassabletile" -> "type"
                    else -> throw IllegalArgumentException("Missing argument name")
                }
                value = unquote(raw)
            }
            require(result.put(name, value) == null) { "Repeated argument $name" }
        } while (take(","))
        require(take(")"))
        return result
    }

    private fun marker(receiver: LogicNode?, key: String): LogicNode {
        val names = when (key) {
            "createmarker" -> listOf("x","y","height","teamid","dir")
            "getasmarker" -> emptyList()
            else -> listOf("x","y","height","diroffset")
        }
        val supplied = mutableMapOf<String,LogicNode>()
        if (take("(") && !take(")")) {
            do {
                val arg = if (tokens.getOrNull(index+1) == "=") next().lowercase().also { require(take("=")) }
                    else requireNotNull(names.getOrNull(supplied.size))
                require(arg in names && arg !in supplied) { "Unknown or repeated marker argument $arg" }
                supplied[arg] = expression(0).also { require(it.type == NUMBER) }
            } while (take(","))
            require(take(")"))
        }
        if (key == "createmarker") require("x" in supplied && "y" in supplied)
        return LogicNode.Call(UNIT,key,names.map { supplied[it] ?: LogicNode.Constant(NUMBER,if (it == "teamid") -1.0 else 0.0) },receiver)
    }

    private fun function(receiver: LogicNode?, name: String): LogicNode {
        require(take("("))
        val args = mutableListOf<LogicNode>()
        val memory = name == "readunitmemory" || name == "eventdata"
        val supplied = mutableMapOf<Int, LogicNode>()
        do {
            val slot = if (memory && tokens.getOrNull(index + 1) == "=") {
                val key = next().lowercase()
                require(take("="))
                listOf("name","type","default").indexOf(key).also { require(it >= 0) }
            } else supplied.size
            require(slot !in supplied)
            supplied[slot] = expression(0)
        } while (take(","))
        repeat(supplied.size) { args.add(requireNotNull(supplied[it])) }
        require(take(")"))
        fun signature(vararg types: LogicType) = require(args.map { it.type } == types.toList())
        val type = when (name) {
            "select" -> {
                require(args.size == 3 && args[0].type == BOOLEAN && args[1].type == args[2].type)
                args[1].type
            }
            "length" -> NUMBER.also { signature(STRING) }
            "str" -> STRING.also { require(args.size == 1) }
            "substring" -> STRING.also { signature(STRING, NUMBER, NUMBER) }
            "distance", "distancesquared", "direction" -> NUMBER.also { signature(NUMBER,NUMBER,NUMBER,NUMBER) }
            "distancebetween", "distancebetweensquared", "directionbetween" -> NUMBER.also { signature(UNIT, UNIT) }
            "int", "sin", "cos", "squareroot" -> NUMBER.also { signature(NUMBER) }
            "readunitmemory", "eventdata" -> {
                require(args.size in 2..3)
                require((args[0] as? LogicNode.Constant)?.value is String)
                val label = ((args[1] as? LogicNode.Constant)?.value as? String)?.lowercase().orEmpty()
                val type = when (label.removeSuffix("[]")) {
                    "bool", "boolean" -> BOOLEAN
                    "number", "double", "float" -> NUMBER
                    "string" -> STRING
                    "unit" -> UNIT
                    else -> throw IllegalArgumentException("Bad memory type")
                }
                if (label.endsWith("[]")) {
                    require(name == "readunitmemory" && args.size == 2)
                    val bracket = take("[")
                    if (!bracket) {
                        require(take("."))
                        if (take("size") || take("length")) return LogicNode.Call(NUMBER,"arraySize",listOf(args.first()),receiver)
                        require(take("get") && take("("))
                    }
                    val cell = expression(0)
                    require(cell.type == NUMBER && take(if (bracket) "]" else ")"))
                    return LogicNode.Call(type,"arrayCell",listOf(args.first(),cell),receiver)
                }
                require(args.size == 2 || args.last().type == type)
                type
            }
            else -> NUMBER.also { signature(NUMBER, NUMBER) }
        }
        if (native != null && name == "select" && args[0] is LogicNode.Constant)
            return args[if ((args[0] as LogicNode.Constant).value == true) 1 else 2]
        if (native != null && name in LogicBoolean.numeric && args.all { it is LogicNode.Constant })
            return LogicNode.Constant(NUMBER, LogicBoolean.calculate(name) { (args[it] as LogicNode.Constant).value as Double })
        return LogicNode.Call(type, if (native != null && name == "str" && args.first().type == UNIT) "unitText" else name, args, receiver)
    }

    private fun unquote(raw: String) = if (raw[0] == '\'' || raw[0] == '"') raw.substring(1, raw.lastIndex) else raw

    private companion object {
        val lexeme = Regex("""[0-9]+(?![Ee][+-]?[0-9])[\p{L}_][\p{L}_0-9]*|[\p{L}_][\p{L}_0-9]*|(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+(?![0-9_\p{L}]))(?:[Ee][+-]?[0-9]+)?|'[^']*'|"[^"]*"|==|!=|>=|<=|&&|\|\||[\[\]().,+*/%=<>!-]""")
        val precedence = mapOf("or" to 1, "||" to 1, "and" to 2, "&&" to 2, "==" to 3, "!=" to 3,
            "<" to 3, ">" to 3, "<=" to 3, ">=" to 3, "+" to 4, "-" to 4, "*" to 5, "/" to 5, "%" to 5)
        val comparisons = setOf("lessthan", "greaterthan", "equalto", "full", "empty")
        val searches = setOf("numberofunitsinteam", "numberofunitsinenemyteam", "numberofunitsinallteams",
            "numberofunitsinneutralteam", "numberofunitsinaggressiveteam", "numberofunitsinallyteam", "numberofunitsinallynotownteam", "hasunitinteam")
        val quantities = setOf("resource", "builtamount", "speed", "maxmovespeed", "energyincludingqueued", "mapwidth", "mapheight", "height", "hp", "shield", "energy", "ammo", "maxhp", "maxenergy", "maxshield",
            "timealive", "customtimer", "lastconverted", "kills", "transportingcount", "queuesize", "ammoincludingqueued", "numberofattachedunits",
            "index", "pricecredits", "credits", "id", "teamid", "x", "y", "dir")
        private val tagCall = Regex("""(?i)\b(?:globalTeamTags|teamTags)\s*\(\s*includes\s*=\s*('[^']*'|"[^"]*"|\w+)\s*\)""")
        val functions = setOf("sin", "cos", "squareroot", "select", "str", "length", "int", "substring", "direction", "distance", "distancesquared", "distancebetween", "directionbetween", "distancebetweensquared", "readunitmemory", "eventdata", "rnd", "min", "max")
        val relations = setOf("own", "ally", "allied", "allynotown", "enemy", "any", "neutral", "notown")
    }
}

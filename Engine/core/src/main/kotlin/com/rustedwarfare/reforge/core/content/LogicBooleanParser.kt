package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.LogicType.*
import com.rustedwarfare.reforge.core.content.internal.ContentPackReadSession
import com.rustedwarfare.reforge.core.content.internal.iniQuotient

internal class LogicBooleanParser(
    private val source: String,
    private val schema: CustomUnitSchema,
    private val globals: Set<String>,
) {
    private val native = ContentPackReadSession.current()?.takeIf { it.nativeMod }
    private val tokens = ArrayList<String>()
    private var index = 0
    private var depth = 0

    init {
        require(source.length <= 8192)
        val expression = tagCall.replace(source.trim().removePrefix("if ").trim()) { call ->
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
            val right = expression(rank + 1)
            require(result.type == right.type) { "Mixed operand types for $op" }
            val type = when (op) {
                "and", "or", "&&", "||" -> BOOLEAN.also { require(result.type == BOOLEAN) }
                "==", "!=" -> BOOLEAN
                ">", ">=", "<", "<=" -> BOOLEAN.also { require(result.type == NUMBER) }
                else -> NUMBER.also { require(result.type == NUMBER) }
            }
            result = if (native != null && type == NUMBER) arithmetic(op, result, right)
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
        if (op == "/" && (b == null || b == 0.0)) native?.noteBoundedDivision(source)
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
            token == "null" -> LogicNode.Constant(UNIT, null)
            token == "not" || token == "!" -> {
                val operand = expression(6).also { require(it.type == BOOLEAN) }
                if (native != null && operand is LogicNode.Constant) LogicNode.Constant(BOOLEAN, operand.value != true)
                else LogicNode.Operation(BOOLEAN, "!", operand)
            }
            token == "-" || token == "+" -> {
                val operand = expression(6).also { require(it.type == NUMBER) }
                if (native != null && operand is LogicNode.Constant)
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

    private fun property(receiver: LogicNode?, key: String): LogicNode {
        if (key in functions) return function(receiver, key)
        if (key == "game") {
            require(receiver == null && take(".") && take("nukesenabled"))
            return property(null, "nukesenabled")
        }
        if (key == "resource" && peek() == "." || key == "global_resource" || key == "memory") {
            require(take("."))
            val name = next()
            val type = when (key) {
                "memory" -> requireNotNull(schema.memory[name]) { "Unknown memory field $name" }
                "resource" -> NUMBER.also { require(known(name)) { "Unknown local resource $name" } }
                else -> NUMBER.also { require(name in globals) { "Unknown global resource $name" } }
            }
            return LogicNode.Property(type, receiver, key, name)
        }
        val args = arguments(key)
        val allowed = when (key) {
            "nearestunit" -> setOf("withinrange", "withtag", "relation", "withouttag")
            in searches -> setOf("withtag", "withinrange", "incompletebuildings", "factoryqueue", "aggressiveteam") + comparisons
            "hasresources" -> args.keys
            "hasflag" -> setOf("id")
            "resource" -> comparisons + "type"
            "tags", "hastags" -> setOf("includes")
            "transporting" -> setOf("slot")
            "numberofattachedunits" -> comparisons + setOf("slot", "withtag")
            "hasactivewaypoint", "isoverpassabletile" -> setOf("type")
            "queuesize", "transportingcount" -> comparisons + "withtag"
            in quantities -> comparisons
            else -> emptySet()
        }
        require(args.keys.all { it in allowed }) { "Invalid arguments to $key" }
        for ((name, value) in args) when {
            key == "hasresources" -> require(known(name) && value.toDouble().isFinite())
            name == "id" -> require(value.toInt() in 0..31)
            name == "slot" -> require(value.toInt() >= 0)
            name == "relation" -> require(value.lowercase() in relations)
            name in setOf("includes", "withtag", "withouttag", "type") -> require(value.isNotBlank())
            name in setOf("empty", "full", "incompletebuildings", "factoryqueue", "aggressiveteam") ->
                require(value.lowercase().toBooleanStrictOrNull() != null)
            else -> require(value.toDouble().isFinite() && (name != "withinrange" || value.toDouble() >= 0.0))
        }
        when (key) {
            "resource" -> require(known(requireNotNull(args["type"]))) { "Unknown resource ${args["type"]}" }
            "tags", "hastags" -> require("includes" in args)
            "hasflag" -> require("id" in args)
            "hasresources" -> require(args.isNotEmpty())
            "nearestunit" -> require("withinrange" in args)
            "isoverpassabletile" -> args["type"]?.let { MovementType.valueOf(it.uppercase()) }
        }
        val type = when (key) {
            "self", "parent", "transporting", "attacking", "customtarget1", "customtarget2", "nearestunit",
            "eventsource", "thisactiontarget", "activewaypointtarget" -> UNIT
            "isinwater", "isoverwater", "overwater", "isflying", "flying", "ismoving", "hastakendamage", "tags", "completed",
            "hasflag", "hasresources", "isenergyfull", "isenergyempty", "hastags", "hasunitinteam", "iscontrolledbyai",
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
                    "timealive", "customtimer" -> when (val arg = raw.lowercase()) {
                        "laterthanseconds" -> "greaterthan"
                        "withinseconds" -> "lessthan"
                        else -> arg
                    }
                    else -> raw.lowercase()
                }
                value = (if (take("-")) "-" else "") + unquote(next())
            } else {
                name = when (function) {
                    "hasflag" -> "id"
                    "tags", "hastags" -> "includes"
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

    private fun function(receiver: LogicNode?, name: String): LogicNode {
        require(take("("))
        val args = mutableListOf<LogicNode>()
        val memory = name == "readunitmemory"
        do {
            if (memory && take(listOf("name", "type", "default").getOrNull(args.size) ?: "")) require(take("="))
            args.add(expression(0))
        } while (take(","))
        require(take(")"))
        fun signature(vararg types: LogicType) = require(args.map { it.type } == types.toList())
        val type = when (name) {
            "select" -> {
                require(args.size == 3 && args[0].type == BOOLEAN && args[1].type == args[2].type)
                args[1].type
            }
            "str" -> STRING.also { require(args.size == 1) }
            "substring" -> STRING.also { signature(STRING, NUMBER, NUMBER) }
            "distancebetween" -> NUMBER.also { signature(UNIT, UNIT) }
            "int", "sin", "cos" -> NUMBER.also { signature(NUMBER) }
            "readunitmemory" -> {
                require(args.size in 2..3)
                require((args[0] as? LogicNode.Constant)?.value is String)
                val type = when (((args[1] as? LogicNode.Constant)?.value as? String)?.lowercase()) {
                    "bool", "boolean" -> BOOLEAN
                    "number", "double", "float" -> NUMBER
                    "string" -> STRING
                    "unit" -> UNIT
                    else -> throw IllegalArgumentException("Bad memory type")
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
        return LogicNode.Call(type, name, args, receiver)
    }

    private fun unquote(raw: String) = if (raw[0] == '\'' || raw[0] == '"') raw.substring(1, raw.lastIndex) else raw

    private companion object {
        val lexeme = Regex("""[\p{L}_][\p{L}_0-9]*|(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)(?:[Ee][+-]?[0-9]+)?|'[^']*'|"[^"]*"|==|!=|>=|<=|&&|\|\||[().,+*/%=<>!-]""")
        val precedence = mapOf("or" to 1, "||" to 1, "and" to 2, "&&" to 2, "==" to 3, "!=" to 3,
            "<" to 3, ">" to 3, "<=" to 3, ">=" to 3, "+" to 4, "-" to 4, "*" to 5, "/" to 5, "%" to 5)
        val comparisons = setOf("lessthan", "greaterthan", "equalto", "full", "empty")
        val searches = setOf("numberofunitsinteam", "numberofunitsinenemyteam", "numberofunitsinallteams",
            "numberofunitsinneutralteam", "hasunitinteam")
        val quantities = setOf("resource", "height", "hp", "shield", "energy", "ammo", "maxhp", "maxenergy", "maxshield",
            "timealive", "customtimer", "kills", "transportingcount", "queuesize", "ammoincludingqueued", "numberofattachedunits",
            "credits", "teamid", "x", "y", "dir")
        private val tagCall = Regex("""(?i)\b(?:globalTeamTags|teamTags)\s*\(\s*includes\s*=\s*('[^']*'|"[^"]*"|\w+)\s*\)""")
        val functions = setOf("sin", "cos", "select", "str", "int", "substring", "distancebetween", "readunitmemory", "rnd", "min", "max")
        val relations = setOf("own", "ally", "allied", "allynotown", "enemy", "any", "neutral", "notown")
    }
}

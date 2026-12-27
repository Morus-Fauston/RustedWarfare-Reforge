package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.LogicType.*

internal class LogicBooleanParser(
    source: String,
    private val schema: CustomUnitSchema,
    private val globals: Set<String>,
) {
    private val tokens = ArrayList<String>()
    private var index = 0
    private var depth = 0

    init {
        require(source.length <= 8192)
        val expression = source.trim().removePrefix("if ").trim()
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
            result = LogicNode.Operation(type, op, result, right)
        }
        depth--
        return result
    }

    private fun primary(): LogicNode {
        val raw = next()
        val token = raw.lowercase()
        var node = when {
            token == "(" -> expression(0).also { require(take(")")) }
            token == "true" || token == "false" -> LogicNode.Constant(BOOLEAN, token == "true")
            token == "null" -> LogicNode.Constant(UNIT, null)
            token == "not" || token == "!" -> LogicNode.Operation(BOOLEAN, "!", expression(6).also { require(it.type == BOOLEAN) })
            token == "-" || token == "+" -> LogicNode.Operation(NUMBER, token, expression(6).also { require(it.type == NUMBER) })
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
        if (key == "resource" || key == "global_resource" || key == "memory") {
            require(take("."))
            val name = next()
            val type = when (key) {
                "memory" -> requireNotNull(schema.memory[name]) { "Unknown memory field $name" }
                "resource" -> NUMBER.also { require(name in schema.local) { "Unknown local resource $name" } }
                else -> NUMBER.also { require(name in globals) { "Unknown global resource $name" } }
            }
            return LogicNode.Property(type, receiver, key, name)
        }
        val args = arguments()
        val allowed = when (key) {
            "nearestunit" -> setOf("withinrange", "withtag", "relation")
            "numberofunitsinteam" -> setOf("withtag", "withinrange", "lessthan", "greaterthan", "equalto")
            "customtimer" -> setOf("lessthan", "greaterthan", "equalto")
            "tags" -> setOf("includes")
            "transporting" -> setOf("slot")
            "energy" -> setOf("empty")
            else -> emptySet()
        }
        require(args.keys.all { it in allowed }) { "Invalid arguments to $key" }
        for ((name, value) in args) when (name) {
            "slot" -> require((value.toIntOrNull() ?: -1) >= 0)
            "relation" -> require(value.lowercase() in relations)
            "includes", "withtag" -> require(value.isNotBlank())
            "empty" -> require(value == "true" || value == "false")
            else -> require(value.toDoubleOrNull()?.let { it.isFinite() && it >= 0.0 } == true)
        }
        if (key == "tags") require("includes" in args)
        if (key == "nearestunit") require("withinrange" in args)
        val type = when (key) {
            "self", "parent", "transporting", "attacking", "customtarget1", "customtarget2", "nearestunit" -> UNIT
            "isinwater", "isoverwater", "overwater", "isflying", "flying", "ismoving", "hastakendamage", "tags", "completed" -> BOOLEAN
            "hp", "maxhp", "shield", "ammo", "height" -> NUMBER
            "energy" -> if ("empty" in args) BOOLEAN else NUMBER
            "customtimer", "numberofunitsinteam" -> if (args.keys.any { it in comparisons }) BOOLEAN else NUMBER
            else -> throw IllegalArgumentException("Unknown unit field $key")
        }
        return LogicNode.Property(type, receiver, key, args = args)
    }

    private fun arguments(): Map<String, String> {
        if (!take("(") || take(")")) return emptyMap()
        val result = linkedMapOf<String, String>()
        do {
            val key = next().lowercase()
            require(take("="))
            require(result.put(key, unquote(next())) == null) { "Repeated argument $key" }
        } while (take(","))
        require(take(")"))
        return result
    }

    private fun unquote(raw: String) = if (raw[0] == '\'' || raw[0] == '"') raw.substring(1, raw.lastIndex) else raw

    private companion object {
        val lexeme = Regex("""[A-Za-z_][A-Za-z_0-9]*|(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)(?:[Ee][+-]?[0-9]+)?|'[^']*'|"[^"]*"|==|!=|>=|<=|&&|\|\||[().,+*/%=<>!-]""")
        val precedence = mapOf("or" to 1, "||" to 1, "and" to 2, "&&" to 2, "==" to 3, "!=" to 3,
            "<" to 3, ">" to 3, "<=" to 3, ">=" to 3, "+" to 4, "-" to 4, "*" to 5, "/" to 5, "%" to 5)
        val comparisons = setOf("lessthan", "greaterthan", "equalto")
        val relations = setOf("own", "ally", "allied", "allynotown", "enemy", "any", "neutral", "notown")
    }
}

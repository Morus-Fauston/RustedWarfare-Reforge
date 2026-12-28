package com.rustedwarfare.reforge.core.content

internal sealed class LogicNode(val type: LogicType) {
    class Constant(type: LogicType, val value: Any?) : LogicNode(type)
    class Call(type: LogicType, val key: String, val args: List<LogicNode>, val receiver: LogicNode?) : LogicNode(type)
    class Operation(type: LogicType, val op: String, val left: LogicNode, val right: LogicNode? = null) : LogicNode(type)
    class Property(type: LogicType, val receiver: LogicNode?, val key: String, val member: String = "",
        val args: Map<String, String> = emptyMap()) : LogicNode(type)
}

/** Compiled once per declaration. Runtime evaluation never reparses text or calls host functions by name. */
internal object LogicBoolean {
    val numeric = setOf("sin","cos","int","squareroot","min","max")
    inline fun calculate(name: String, num: (Int) -> Double): Double = when (name) {
        "squareroot" -> StrictMath.sqrt(num(0)).also { require(it.isFinite()) }
        "sin" -> StrictMath.sin(StrictMath.toRadians(num(0)))
        "cos" -> StrictMath.cos(StrictMath.toRadians(num(0)))
        "int" -> num(0).toInt().toDouble()
        "min" -> minOf(num(0),num(1))
        "max" -> maxOf(num(0),num(1))
        else -> error("Unknown numeric function")
    }


    // An inactive mode can leave the denominator of a team ratio at zero. Test independent
    // gates before ratios, preserving short-circuit groups and the order of random draws.
    fun guardRatios(root: LogicNode, section: String): LogicNode {
        val session = com.rustedwarfare.reforge.core.content.internal.ContentPackReadSession.current()
            ?.takeIf { it.nativeMod } ?: return root
        if (root !is LogicNode.Operation || root.op !in setOf("and","&&")) return root
        fun LogicNode?.contains(key: String): Boolean = when (this) {
            is LogicNode.Call -> this.key == key || receiver.contains(key) || args.any { it.contains(key) }
            is LogicNode.Operation -> op == key || left.contains(key) || right.contains(key)
            is LogicNode.Property -> receiver.contains(key)
            else -> false
        }
        if (!root.contains("ini/") || root.contains("rnd")) return root
        val terms = mutableListOf<LogicNode>()
        fun collect(node: LogicNode) {
            if (node is LogicNode.Operation && (node.op == "and" || node.op == "&&")) {
                collect(node.left)
                collect(checkNotNull(node.right))
            } else terms.add(node)
        }
        collect(root)
        val (ratios,gates) = terms.partition { it.contains("ini/") }
        val ordered = gates + ratios
        if (ordered == terms) return root
        session.noteTranslation(section,"autoTrigger","Independent gates checked before ratios. Active 0/0 aborts the match.")
        return ordered.reduce { left,right -> LogicNode.Operation(LogicType.BOOLEAN,"and",left,right) }
    }

    fun compile(source: String, schema: CustomUnitSchema, expected: LogicType = LogicType.BOOLEAN,
        globals: Set<String> = schema.global.keys): LogicNode =
        LogicBooleanParser(source, schema, globals).parse().also { require(it.type == expected) { "Expected $expected, got ${it.type}" } }

    fun assignment(key: String, source: String, schema: CustomUnitSchema, globals: Set<String> = schema.global.keys) =
        compile(source, schema, requireNotNull(schema.memory[key]) { "Unknown memory field $key" }, globals)
}

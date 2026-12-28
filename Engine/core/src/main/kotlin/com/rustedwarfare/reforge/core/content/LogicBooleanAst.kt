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


    // A score gate may run before its per-team census. Only a pure resource threshold
    // can be guarded this way. No assignment, coordinate or random draw is rewritten.
    private fun scoreGate(term: LogicNode, section: String, schema: CustomUnitSchema): LogicNode {
        if (!section.startsWith("hiddenAction_") || term !is LogicNode.Operation ||
            term.op !in setOf(">",">=","<","<=")) return term
        fun LogicNode.local(key: String, teamScore: Boolean = false): Boolean {
            if (this !is LogicNode.Property || this.key != key || type != LogicType.NUMBER) return false
            if (receiver != null && !(receiver is LogicNode.Property && receiver.receiver == null && receiver.key == "self")) return false
            if (key == "memory") return schema.memory[member] == LogicType.NUMBER
            return member !in standardResources && (member in schema.local || teamScore && member in schema.global)
        }
        if (!term.left.local("resource",teamScore = true)) return term
        val ratio = term.right as? LogicNode.Operation ?: return term
        val divisor = ratio.right ?: return term
        if (ratio.op != "ini/" || !divisor.local("memory")) return term
        val product = ratio.left as? LogicNode.Operation ?: return term
        if (product.op != "*") return term
        val factor = (product.left as? LogicNode.Constant)?.value as? Double ?: return term
        val quantity = product.right ?: return term
        if (factor <= 0.0 || !quantity.local("resource")) return term
        com.rustedwarfare.reforge.core.content.internal.ContentPackReadSession.current()?.noteTranslation(
            section,"autoTrigger","Uninitialized score threshold (0/0) is false until the next trigger check.")
        fun nonzero(value: LogicNode) = LogicNode.Operation(LogicType.BOOLEAN,"!=",value,
            LogicNode.Constant(LogicType.NUMBER,0.0))
        val initialized = LogicNode.Operation(LogicType.BOOLEAN,"or",nonzero(divisor),nonzero(product))
        return LogicNode.Operation(LogicType.BOOLEAN,"and",initialized,term)
    }

    // An inactive mode can leave the denominator of a team ratio at zero. Test independent
    // gates before ratios, preserving short-circuit groups and the order of random draws.
    fun guardRatios(root: LogicNode, section: String, schema: CustomUnitSchema): LogicNode {
        val session = com.rustedwarfare.reforge.core.content.internal.ContentPackReadSession.current()
            ?.takeIf { it.nativeMod } ?: return root
        if (root !is LogicNode.Operation || root.op !in setOf("and","&&")) return scoreGate(root,section,schema)
        fun LogicNode?.contains(key: String): Boolean = when (this) {
            is LogicNode.Call -> this.key == key || receiver.contains(key) || args.any { it.contains(key) }
            is LogicNode.Operation -> op == key || left.contains(key) || right.contains(key)
            is LogicNode.Property -> receiver.contains(key)
            else -> false
        }
        if (!root.contains("ini/")) return root
        val terms = mutableListOf<LogicNode>()
        fun collect(node: LogicNode) {
            if (node is LogicNode.Operation && (node.op == "and" || node.op == "&&")) {
                collect(node.left)
                collect(checkNotNull(node.right))
            } else terms.add(node)
        }
        collect(root)
        val (ratios,gates) = terms.partition { it.contains("ini/") }
        val ordered = if (root.contains("rnd")) terms else gates + ratios
        if (ordered != terms) session.noteTranslation(section,"autoTrigger","Independent gates checked before ratios.")
        return ordered.map { scoreGate(it,section,schema) }.reduce { left,right -> LogicNode.Operation(LogicType.BOOLEAN,"and",left,right) }
    }

    fun compile(source: String, schema: CustomUnitSchema, expected: LogicType = LogicType.BOOLEAN,
        globals: Set<String> = schema.global.keys): LogicNode =
        LogicBooleanParser(source, schema, globals).parse().also { require(it.type == expected) { "Expected $expected, got ${it.type}" } }

    fun assignment(key: String, source: String, schema: CustomUnitSchema, globals: Set<String> = schema.global.keys) =
        compile(source, schema, requireNotNull(schema.memory[key]) { "Unknown memory field $key" }, globals)
}

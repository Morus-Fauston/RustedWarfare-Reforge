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
    val numeric = setOf("sin","cos","int","min","max")
    inline fun calculate(name: String, num: (Int) -> Double): Double = when (name) {
        "sin" -> StrictMath.sin(StrictMath.toRadians(num(0)))
        "cos" -> StrictMath.cos(StrictMath.toRadians(num(0)))
        "int" -> num(0).toInt().toDouble()
        "min" -> minOf(num(0),num(1))
        "max" -> maxOf(num(0),num(1))
        else -> error("Unknown numeric function")
    }


    fun compile(source: String, schema: CustomUnitSchema, expected: LogicType = LogicType.BOOLEAN,
        globals: Set<String> = schema.global.keys): LogicNode =
        LogicBooleanParser(source, schema, globals).parse().also { require(it.type == expected) { "Expected $expected, got ${it.type}" } }

    fun assignment(key: String, source: String, schema: CustomUnitSchema, globals: Set<String> = schema.global.keys) =
        compile(source, schema, requireNotNull(schema.memory[key]) { "Unknown memory field $key" }, globals)
}

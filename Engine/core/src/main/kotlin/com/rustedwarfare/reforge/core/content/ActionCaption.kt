package com.rustedwarfare.reforge.core.content

/** Native button text. Only scalar queries on this instance are eligible for interpolation. */
internal class ActionCaption private constructor(private val parts: List<LogicNode>) {
    private val literal = ((parts.singleOrNull() as? LogicNode.Constant)?.value as? String)
        ?.let(::clean)?.takeIf { it.isNotEmpty() && "%{" !in it }

    fun sample(read: (LogicNode) -> Any?): String? {
        if (literal != null) return literal
        return try {
            val text = buildString {
                for (part in parts) {
                    val value = read(part)
                    append(if (value is Double) value.toString().removeSuffix(".0") else value)
                    require(length <= 4096)
                }
            }
            clean(text).takeIf { it.isNotBlank() && "%{" !in it }
        } catch (_: IllegalArgumentException) {
            // An undefined display value must not fail a simulation or change action availability.
            null
        }
    }

    companion object {
        private val fields = setOf("memory","resource","hp","maxhp","shield","maxshield","energy","maxenergy",
            "ammo","kills","timealive","customtimer","speed","height","armour","maxattackrange")
        private val calls = LogicBoolean.numeric + setOf("select","arrayCell","arraySize","str","hasflag")
        private fun local(receiver: LogicNode?) = receiver == null ||
            receiver is LogicNode.Property && receiver.key == "self" && receiver.receiver == null

        private fun safe(node: LogicNode): Boolean = node.type != LogicType.UNIT && when (node) {
            is LogicNode.Constant -> true
            is LogicNode.Operation -> safe(node.left) && node.right?.let(::safe) != false
            is LogicNode.Property -> local(node.receiver) && node.key in fields
            is LogicNode.Call -> local(node.receiver) && node.key in calls && node.args.all(::safe)
        }

        private fun clean(value: String) = value.replace("\\n","\n").filterNot {
            it.category == CharCategory.FORMAT || it.isISOControl() && it != '\n'
        }.trim()

        fun compile(raw: String, parse: (String) -> LogicNode): ActionCaption {
            val text = clean(raw)
            require(text.isNotEmpty() && text.length <= 4096)
            val parts = mutableListOf<LogicNode>()
            var index = 0
            while (index < text.length) {
                val start = text.indexOf("%{",index).let { if (it < 0) text.length else it }
                if (start > index) parts += LogicNode.Constant(LogicType.STRING,text.substring(index,start))
                if (start == text.length) break
                val end = text.indexOf('}',start+2)
                require(end >= 0 && parts.size < 65)
                val node = parse(text.substring(start+2,end))
                require(safe(node))
                parts += node
                index = end+1
            }
            return ActionCaption(parts)
        }
    }
}

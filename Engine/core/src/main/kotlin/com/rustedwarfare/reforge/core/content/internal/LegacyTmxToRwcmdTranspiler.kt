package com.rustedwarfare.reforge.core.content.internal

/** Emits ordinary script states and procedures. Dispatch order follows document order. */
internal class LegacyTmxToRwcmdTranspiler(
    private val nodes: List<LegacyNode>,
    private val rules: MutableMap<String, String>,
    private val win: String?,
) {
    private val triggers = nodes.filter { it.kind !in setOf("", "point") }
    private val actions = LegacyEffects(nodes)
    private val byId = triggers.asReversed().associateBy { it.id }
    private val enabledBy = reverseLinks(false)
    private val disabledBy = reverseLinks(true)
    private val triggerNames = mutableSetOf("mission", "victory")

    private fun reverseLinks(off: Boolean): Map<String, List<LegacyNode>> {
        val links = mutableMapOf<String, MutableList<LegacyNode>>()
        for (node in triggers) {
            val key = if (off) "deactivateIds" else if (node["activateIds"] != null) "activateIds" else "alsoActivate"
            for (target in node.links(key)) {
                require(target in byId) { "Unknown trigger target: $target" }
                links.getOrPut(target) { mutableListOf() } += node
            }
        }
        return links
    }
    private val declarations = StringBuilder()
    private val body = StringBuilder()
    private val start = StringBuilder()

    fun compile(): Map<String, String> {
        val effects = StringBuilder()
        for (node in triggers) {
            node.owner?.let { rules["seat.$it.present"] = "true" }
            effects.appendLine("export proc run${node.index}() {")
            effects.appendLine(actions.emit(node))
            effects.appendLine("}")
            emitTrigger(node)
            require(effects.length <= 1_048_576 && body.length <= 1_048_576) { "Generated script exceeds module budget" }
        }
        for ((key, value) in rules) {
            if (key.endsWith(".disableAi") && value == "true") start.appendLine("rule disableAi ${key.split('.')[1]} on")
        }
        if (triggers.isEmpty() && win == null && start.isEmpty()) {
            if (rules.isEmpty()) return emptyMap()
            return mapOf("scripts/main.rwcmd" to "state ready: bool = true\n")
        }
        val main = buildString {
            if (effects.isNotEmpty()) appendLine("""use "scripts/effects.rwcmd" as fx""")
            appendLine("state clock: int = 0")
            append(declarations)
            if (start.isNotEmpty()) appendLine("on start {\n$start}")
            appendLine("every 15t warmup=15t id=mission {")
            appendLine("set state.clock += 15")
            appendLine("}")
            append(body)
            if (win != null) {
                appendLine("every 15t id=victory {")
                val success = victory()
                if (success != null) appendLine("if $success {\noutcome victory player:p1\n} else {")
                appendLine("if count(@e[ally=p1]) == 0 {\noutcome defeat allied:p1\n}")
                if (success != null) appendLine("}")
                appendLine("}")
            }
        }
        require(main.toByteArray().size <= 1_048_576 && effects.toString().toByteArray().size <= 1_048_576) {
            "Generated script exceeds module budget"
        }
        return linkedMapOf("scripts/main.rwcmd" to main).apply {
            if (effects.isNotEmpty()) put("scripts/effects.rwcmd", effects.toString())
        }
    }

    private fun victory(): String? = when (win) {
        null, "none" -> null
        "requiredobjectives" -> triggers.filter { it.kind == "objective" }.joinToString(" && ") { it.active }.ifBlank { "true" }
        "allunitsandbuildings" -> "count(@e[enemy=p1]) == 0"
        "allbuildings" -> "count(@e[enemy=p1,filter=building]) == 0"
        "mainbuildings" -> "count(@e[enemy=p1,filter=base]) == 0"
        "commandcenter" -> "count(@e[enemy=p1,filter=command]) == 0"
        else -> throw IllegalArgumentException("Unsupported winCondition: $win")
    }

    private fun dependencies(n: LegacyNode, off: Boolean): List<String> {
        val key = if (off) "deactivatedBy" else if (n["whenActivatedIds"] != null) "whenActivatedIds" else "activatedBy"
        val sources = linkedSetOf<LegacyNode>()
        for (id in n.links(key)) {
            sources += requireNotNull(byId[id]) { "${n.id}: missing dependency $id" }
        }
        if (byId[n.id] === n) sources += (if (off) disabledBy else enabledBy)[n.id].orEmpty()
        return sources.map { it.active }
    }

    private fun emitTrigger(n: LegacyNode) = with(n) {
        val delay = ticks("delay")
        val warm = ticks("warmup") ?: 0
        val repeat = ticks("repeatDelay")?.takeIf { it > 0 }
        val reset = ticks("resetActivationAfter")
        val cap = get("repeatCount")?.toInt()?.also { require(it > 0) { "Invalid repeatCount" } }
        val all = flag("allToActivate")
        val checks = dependencies(n, false).toMutableList()
        val off = dependencies(n, true).joinToString(" || ")
        val last = "state.last$index"
        val since = "state.since$index"
        val used = "state.used$index"
        val count = "state.fires$index"
        declarations.appendLine("state a$index: bool = false")
        if (repeat != null || reset != null) declarations.appendLine("state last$index: int = 0")
        if (warm > 0) declarations.appendLine("state since$index: int = 0")
        if (cap != null) declarations.appendLine("state fires$index: int = 0")
        if (delay != null) {
            declarations.appendLine("state used$index: bool = false")
            // A delay is a one-shot input. After consumption remove it from both ANY and ALL.
            if (all && (checks.isNotEmpty() || kind in setOf("unitdetect", "teamtagdetect"))) {
                checks += "($used || state.clock >= $delay)"
            } else {
                checks += "(!$used && state.clock >= $delay)"
            }
        }
        actions.condition(n)?.let { checks += "($it)" }
        val condition = if (delay != null && checks.size == 1 && !all) "state.clock >= $delay"
        else checks.joinToString(if (all) " && " else " || ").ifBlank { (!all).toString() }
        val objective = kind == "objective"
        val text = actions.label(n)
        if (objective) start.appendLine("objective set obj$index active $text")
        with(body) {
            var triggerName = if (id.matches(Regex("[a-z_][a-z0-9_]*"))) id else "trigger$index"
            while (!triggerNames.add(triggerName)) triggerName += "_$index"
            appendLine("every 15t id=$triggerName {")
            if (reset != null) {
                appendLine("if $active && state.clock - $last >= $reset {")
                appendLine("set $active = false")
                if (objective) appendLine("objective set obj$index active $text")
                appendLine("}")
            }
            if (off.isNotEmpty()) {
                appendLine("if $off {")
                if (objective) appendLine("if $active {\nobjective set obj$index active $text\n}")
                appendLine("set $active = false")
                if (warm > 0) appendLine("set $since = 0")
                appendLine("} else {")
            }
            if (cap != null) appendLine("if $count < $cap {")
            val pending = "(!$active && ($condition))"
            if (warm > 0) {
                appendLine("if !$active {\nif $condition {\nif $since == 0 {\nset $since = state.clock\n}\n} else {\nset $since = 0\n}\n}")
            }
            val ready = if (warm == 0) pending else "(!$active && $since > 0 && state.clock - $since >= $warm)"
            val again = if (repeat != null) " || ($active && state.clock - $last >= $repeat)" else ""
            appendLine("if $ready$again {")
            appendLine("set $active = true")
            if (repeat != null || reset != null) appendLine("set $last = state.clock")
            if (cap != null) appendLine("set $count += 1")
            appendLine("call fx.run$index()")
            appendLine("}")
            if (cap != null) appendLine("}")
            if (off.isNotEmpty()) appendLine("}")
            if (delay != null) appendLine("if state.clock >= $delay {\nset $used = true\n}")
            appendLine("}")
        }
    }
}

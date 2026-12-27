package com.rustedwarfare.reforge.core.content.internal

/** Bounded expansion keeps randomness on the map logic stream, including independent per-copy rolls. */
internal object LegacySpawn {
    private val entry = Regex("""([A-Za-z0-9._:-]+)(?:\s*\*\s*(\d+))?(?:\s*\(([^()]*)\))?""")
    private val supported = setOf(
        "offsetx", "offsety", "offsetdir", "offsetheight", "offsetrandomx", "offsetrandomy",
        "offsetrandomxy", "offsetrandomdir", "spawnchance", "maxspawnlimit", "falling",
    )

    fun generate(node: LegacyNode, owner: String): String = buildString {
        val raw = requireNotNull(node["spawnUnits"]) { "Missing spawnUnits" }
        if (raw.equals("none", true)) return@buildString
        val center = node.geometry.shape.center()
        var copies = 0
        var pos = 0
        while (pos < raw.length) {
            val part = entry.matchAt(raw, pos) ?: throw IllegalArgumentException("Invalid spawnUnits at $pos")
            pos = part.range.last + 1
            while (pos < raw.length && raw[pos].isWhitespace()) pos++
            if (pos < raw.length) {
                require(raw[pos++] == ',') { "Expected spawnUnits comma" }
                while (pos < raw.length && raw[pos].isWhitespace()) pos++
            }
            val (type, amount, options) = part.destructured
            val args = linkedMapOf<String, String>()
            for (field in options.split(',').filter { it.isNotBlank() }) {
                val k = field.substringBefore('=').trim().lowercase()
                require(k in supported && '=' in field && k !in args) { "Unsupported spawnUnits.$k" }
                args[k] = field.substringAfter('=').trim()
            }
            fun number(k: String, fallback: Double = 0.0): Double =
                (args[k]?.toDouble() ?: fallback).also { require(it.isFinite()) }
            val count = amount.ifBlank { "1" }.toInt()
            require(count in 1..(1024 - copies)) { "spawnUnits exceeds copy budget" }
            val chance = number("spawnchance", 1.0).also { require(it in 0.0..1.0) }
            val cap = args["maxspawnlimit"]?.toInt()?.also { require(it >= 0) }
            val falling = args["falling"]?.lowercase()?.toBooleanStrict() ?: node.flag("falling")
            val height = number("offsetheight") + if (falling) 170.0 else 0.0
            val limit = "limit$copies"
            if (cap != null) appendLine("let $limit = 0")
            repeat(count) { i ->
                val ordinal = copies++
                fun variable(k: String, base: Double, spread: Double): String {
                    require(spread >= 0.0 && base.isFinite())
                    if (spread == 0.0) return base.toString()
                    appendLine("let $k$ordinal = $base + rand.float(${-spread}, $spread)")
                    return "\$$k$ordinal"
                }
                if (chance < 1.0) appendLine("if rand.chance($chance) {")
                if (cap != null) appendLine("if $limit < $cap {\nset $limit += 1")
                val xy = number("offsetrandomxy")
                val x = variable("x", center.x + number("offsetx") + i, number("offsetrandomx", xy))
                val y = variable("y", center.y + number("offsety"), number("offsetrandomy", xy))
                val dir = variable("d", number("offsetdir"), number("offsetrandomdir"))
                appendLine("spawn $type $x $y $owner heading=$dir height=$height")
                if (cap != null) appendLine("}")
                if (chance < 1.0) appendLine("}")
            }
        }
    }
}

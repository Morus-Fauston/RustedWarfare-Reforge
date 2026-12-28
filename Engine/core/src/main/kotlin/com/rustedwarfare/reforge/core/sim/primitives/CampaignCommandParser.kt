package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser.Token
import com.rustedwarfare.reforge.core.sim.text.RichTextParser
import com.rustedwarfare.reforge.core.sim.text.TextDisplayLimits

internal object CampaignCommandParser {
    private val name = Regex("[A-Za-z0-9._-]+")

    private fun options(args: List<Token>, keys: Set<String>): Map<String, String>? {
        val result = linkedMapOf<String, String>()
        for (arg in args) {
            val key = arg.text.substringBefore('=')
            val value = arg.text.substringAfter('=', "")
            if (key !in keys || value.isBlank() || result.put(key, value) != null) return null
        }
        return result
    }

    fun button(tokens: List<Token>): WorldPrimitiveParseResult {
        fun invalid() = WorldPrimitiveParseResult.Rejected("invalid-button", tokens.last().startIndex + 1)
        val op = tokens.getOrNull(1)?.text ?: return invalid()
        if (op in setOf("enable", "disable", "clear")) {
            if (tokens.size != 3) return invalid()
            val id = tokens[2].text
            if (id != "*" && !name.matches(id)) return invalid()
            return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Button(op, id))
        }
        if (op !in setOf("world", "screen") || tokens.size < 6 || tokens[2].text != "set") return invalid()
        val id = tokens[3].text
        val target = tokens[4].text
        if (!name.matches(id) || target.isBlank() || tokens[5].text.isBlank()) return invalid()
        if (op == "screen" && com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor.fromWireName(target) == null) return invalid()
        if (op == "world" && target.startsWith('@') && WorldPrimitiveParser.parseObjectRef(target, true) == null) return invalid()
        val args = options(tokens.drop(6), setOf("audience", "enabled", "cooldown", "hotkey", "disabled_hint")) ?: return invalid()
        val audience = WorldPrimitiveParserAdvanced.parseAudience(args["audience"] ?: "all") ?: return invalid()
        val enabled = (args["enabled"] ?: "true").toBooleanStrictOrNull() ?: return invalid()
        val cooldown = args["cooldown"]?.let { WorldPrimitiveParserAdvanced.parseDurationTicks(it) ?: return invalid() } ?: 0
        val key = args["hotkey"]?.uppercase()
        if (key != null && !name.matches(key)) return invalid()
        return WorldPrimitiveParseResult.Parsed(
            WorldPrimitiveCommand.Button(op, id, target, tokens[5].text, audience, enabled, cooldown, key, args["disabled_hint"]),
        )
    }

    fun world(tokens: List<Token>): WorldPrimitiveParseResult {
        fun invalid() = WorldPrimitiveParseResult.Rejected("invalid-world-control", tokens.last().startIndex + 1)
        val select = tokens.getOrNull(1)?.text == "select"
        val index = if (select) 2 else 1
        val op = tokens.getOrNull(index)?.text ?: return invalid()
        val ids = tokens.getOrNull(index + 1)?.text?.split(',') ?: return invalid()
        if (ids.any { !name.matches(it) } || ids.distinct().size != ids.size || (op != "set" && ids.size != 1)) return invalid()
        val keys = when {
            select && op == "allow" -> setOf("audience", "label")
            select && op == "revoke" -> setOf("audience", "fallback")
            select && op == "set" -> setOf("audience")
            !select && op == "sleep" -> setOf("hide_tab", "fallback")
            !select && op == "wake" -> emptySet()
            !select && op == "destroy" -> setOf("fallback")
            else -> return invalid()
        }
        val args = options(tokens.drop(index + 2), keys) ?: return invalid()
        val audience = WorldPrimitiveParserAdvanced.parseAudience(args["audience"] ?: "all") ?: return invalid()
        val hide = (args["hide_tab"] ?: "true").toBooleanStrictOrNull() ?: return invalid()
        val fallback = args["fallback"]
        if (fallback != null && !name.matches(fallback)) return invalid()
        return WorldPrimitiveParseResult.Parsed(
            WorldPrimitiveCommand.WorldControl(op, ids, audience, fallback, args["label"], hide),
        )
    }

    fun display(tokens: List<Token>, text: Boolean): WorldPrimitiveParseResult {
        fun invalid() = WorldPrimitiveParseResult.Rejected("invalid-display", tokens.last().startIndex + 1)
        val scope = tokens.getOrNull(1)?.text ?: return invalid()
        val clear = if (text) 2 else 1
        if (tokens.getOrNull(clear)?.text == "clear") {
            if (tokens.size != clear + 2) return invalid()
            val id = tokens.last().text
            if (id != "*" && !name.matches(id)) return invalid()
            return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Display(id, if (text) "text" else "marker"))
        }
        if (scope !in setOf("area", "unit") || tokens.size < 6 || tokens[2].text != "set") return invalid()
        val id = tokens[3].text
        val target = tokens[4].text
        val body = tokens[5].text
        if (!name.matches(id) || target.isBlank()) return invalid()
        if (scope == "area" && WorldPrimitiveParser.parseObjectRef(target, true) == null) return invalid()
        if (text && (body.isBlank() || TextDisplayLimits.validateTextBody(body) != null)) return invalid()
        if (!text && body != "rect" && body != "circle" && (body != "arrow" || scope != "unit")) return invalid()
        val keys = when {
            text -> setOf("ttl", "offsetY", "offsety")
            scope == "area" -> setOf("pulse", "minimap", "color")
            else -> setOf("offscreen", "minimap", "color", "pulse")
        }
        val args = options(tokens.drop(6), keys + setOf("audience", "visibility")) ?: return invalid()
        val visibility = args["visibility"] ?: "fog"
        val mini = args["minimap"] ?: "none"
        if (visibility !in setOf("fog", "always") || mini !in setOf("none", "pulse", "icon")) return invalid()
        val offset = (args["offsetY"] ?: args["offsety"] ?: "0").toDoubleOrNull()?.takeIf { it.isFinite() } ?: return invalid()
        val cmd = WorldPrimitiveCommand.Display(
            id, if (text) "text" else scope, target, if (text) "text" else body,
            args["color"]?.let { RichTextParser.parseColorSpec(it) ?: return invalid() } ?: 0xffbe42,
            (args["pulse"] ?: "true").toBooleanStrictOrNull() ?: return invalid(),
            (args["offscreen"] ?: "false").toBooleanStrictOrNull() ?: return invalid(),
            mini, visibility == "fog", WorldPrimitiveParserAdvanced.parseAudience(args["audience"] ?: "all") ?: return invalid(),
            if (text) body else "", args["ttl"]?.let { WorldPrimitiveParserAdvanced.parseDurationTicks(it) ?: return invalid() }, offset,
        )
        return WorldPrimitiveParseResult.Parsed(cmd)
    }

    private val soundPath = Regex("assets/sounds/[A-Za-z0-9_-][A-Za-z0-9_.-]*[.]ogg")
    private val soundId = Regex("[A-Za-z0-9_.-]+(?::[A-Za-z0-9_./-]+)?")

    fun sound(tokens: List<Token>): WorldPrimitiveParseResult {
        fun invalid() = WorldPrimitiveParseResult.Rejected("invalid-sfx", tokens.last().startIndex + 1)
        if (tokens.size < 3 || tokens[1].text != "play") return invalid()
        val id = tokens[2].text
        if (".." in id || !soundPath.matches(id) && !soundId.matches(id)) return invalid()
        val tail = tokens.drop(3).toMutableList()
        val at = tail.indexOfFirst { it.text.startsWith("at=") }
        val target = tail.getOrNull(at)?.text?.substringAfter('=')
        val x = target?.toDoubleOrNull()
        val point = if (x != null) {
            val y = tail.getOrNull(at + 1)?.text?.toDoubleOrNull() ?: return invalid()
            if (!x.isFinite() || !y.isFinite()) return invalid()
            tail.removeAt(at + 1)
            Position(x, y)
        } else null
        if (target?.startsWith('@') == true && WorldPrimitiveParser.parseObjectRef(target, true) == null) return invalid()
        val args = options(tail, setOf("at", "volume", "audience")) ?: return invalid()
        val volume = (args["volume"] ?: "1").toFloatOrNull()?.takeIf { it in 0f..2f } ?: return invalid()
        val audience = WorldPrimitiveParserAdvanced.parseAudience(args["audience"] ?: "all") ?: return invalid()
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Sound(id, target, point, volume, audience))
    }
}

package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.script.ScriptValue

internal object UnitModifiers {
    private val key = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*")
    private val stats = setOf("max_hp", "max_shield", "armor", "damage_taken_mul", "damage_mul",
        "reload_mul", "attack_range_mul", "move_speed_mul")
    private val flags = setOf("invulnerable", "stun_immune", "untargetable", "hold_fire")
    private val rates = setOf("regen_hp", "regen_shield")

    fun valid(kind: String, options: Map<String, String>, clear: Boolean = false): Boolean {
        if (kind == "trait" && clear) return options.isEmpty()
        if (!clear && options.isEmpty()) return false
        return options.all { (name, raw) ->
            if (kind == "stat") when {
                name == "patch" -> raw != "action" && (key.matches(raw) || clear && raw == "*")
                clear -> false
                name == "duration" -> WorldPrimitiveParserAdvanced.parseDurationTicks(raw) != null
                name == "keep_hp" -> raw.toBooleanStrictOrNull() != null
                name == "display_name" -> raw.isNotBlank() && raw.length <= 256 && raw.none { it.isISOControl() }
                name == "sight_range" -> raw.toIntOrNull()?.let { it in 0..65535 } == true
                name in stats -> raw.toDoubleOrNull()?.let { it in 0.0..1e12 && (name != "max_hp" || it >= 1.0) } == true
                else -> false
            } else when (name) {
                "combat_delay" -> raw in setOf("0", "0t", "0s") || WorldPrimitiveParserAdvanced.parseDurationTicks(raw) != null
                in rates -> raw.removeSuffix("/s").toDoubleOrNull()?.let { it in -1e12..1e12 } == true
                in flags -> raw.toBooleanStrictOrNull() != null
                else -> false
            }
        }
    }

    fun parse(kind: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        fun bad() = WorldPrimitiveParseResult.Rejected("invalid-$kind", tokens.last().startIndex + 1)
        val op = tokens.getOrNull(1)?.text ?: return bad()
        val raw = tokens.getOrNull(2)?.text ?: return bad()
        val target = WorldPrimitiveParser.parseTargetSpecInternal(raw).first ?: return bad()
        val args = linkedMapOf<String, String>()
        if (kind == "uvar") {
            val name = tokens.getOrNull(3)?.text ?: return bad()
            if (!key.matches(name) || op !in setOf("get","set") || tokens.size != (if (op == "get") 4 else 5)) return bad()
            args["name"] = name
            if (op == "set") args[if (tokens[4].wasQuoted) "literal" else "value"] = tokens[4].text
        } else {
            if (op != "set" && op != "clear") return bad()
            for (token in tokens.drop(3)) {
                val name = token.text.substringBefore('=')
                if ('=' !in token.text || args.put(name, token.text.substringAfter('=')) != null) return bad()
            }
            if (!valid(kind, args, op == "clear")) return bad()
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Modify(kind, target, op == "clear", args))
    }

    fun apply(table: UnitSlots, unit: MutableUnit, kind: String, clear: Boolean, a: Map<String,String>, step: Long) {
        val data = table.edit(unit)
        val old = table.maxHp(unit)
        if (kind == "stat") {
            val id = a["patch"] ?: "base"
            if (clear) {
                if (id != "*") data.patch(id, null) else {
                    data.patches.keys.removeAll { it != "action" && ':' !in it }
                    data.recompute()
                }
            } else {
                val ttl = a["duration"]?.let { checkNotNull(WorldPrimitiveParserAdvanced.parseDurationTicks(it)) }
                data.patch(id, StatPatch(
                    maxHp = a["max_hp"]?.toDouble(), maxShield = a["max_shield"]?.toDouble(), armour = a["armor"]?.toDouble(),
                    damage = a["damage_mul"]?.toDouble() ?: 1.0, fireRate = a["reload_mul"]?.toDouble() ?: 1.0,
                    speed = a["move_speed_mul"]?.toDouble() ?: 1.0, range = a["attack_range_mul"]?.toDouble() ?: 1.0,
                    taken = a["damage_taken_mul"]?.toDouble() ?: 1.0, sight = a["sight_range"]?.toInt(),
                    displayName = a["display_name"], untilStep = if (ttl == null) Long.MAX_VALUE else Math.addExact(step,ttl.toLong()),
                ))
            }
        } else {
            data.traits = if (clear) null else UnitTraits(
                a["regen_hp"]?.removeSuffix("/s")?.toDouble() ?: 0.0,
                a["regen_shield"]?.removeSuffix("/s")?.toDouble() ?: 0.0,
                a["combat_delay"]?.let { WorldPrimitiveParserAdvanced.parseDurationTicks(it) } ?: 0,
                a["invulnerable"].toBoolean(), a["stun_immune"].toBoolean(),
                a["untargetable"].toBoolean(), a["hold_fire"].toBoolean(),
            )
            if (data.traits?.stunImmune == true) data.patch("weapon:hold", null)
        }
        table.refresh(unit, data, old, a["keep_hp"].toBoolean())
    }

    fun execute(ctx: SimulationContext, cmd: WorldPrimitiveCommand.Modify, step: Long, world: String?,
                random: SelectorRandomSource?): WorldPrimitiveReceipt {
        val root = checkNotNull(ctx.rootScenario)
        val state = ctx.currentStepState
        fun reject(reason: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, cmd, step, code = reason)
        val targets = WorldTargetSelector.resolveTargetSpec(state, root, cmd.target, world ?: root.defaultWorldId, random)
        if (targets is SelectorResolveResult.Error) return reject(targets.code)
        val matched = (targets as SelectorResolveResult.Matched).entities
        if (matched.isEmpty() && cmd.target is TargetSpec.UnitId) return reject("unknown-unit")
        val out = linkedMapOf<String,String>()
        val affected = mutableListOf<String>()
        for ((wid, selected) in matched) {
            ctx.subWorldCoordinator.withMountedSubWorld(wid) {
                ctx.subWorldCoordinator.ensureSlotMutableAndMounted(wid, wake = false)
                val unit = ctx.units.getValue(selected.unitId)
                val table = state.slots
                if (cmd.kind == "uvar") {
                    val a = cmd.options
                    val name = a.getValue("name")
                    val raw = a["value"] ?: a["literal"]
                    if (raw != null) {
                        val value = when {
                            "literal" in a -> ScriptValue.StrVal(raw)
                            raw.toBooleanStrictOrNull() != null -> ScriptValue.BoolVal(raw.toBoolean())
                            raw.toLongOrNull() != null -> ScriptValue.IntVal(raw.toLong())
                            raw.toDoubleOrNull()?.isFinite() == true -> ScriptValue.FloatVal(raw.toDouble())
                            else -> ScriptValue.StrVal(raw)
                        }
                        val data = table.edit(unit)
                        val vars = data.variables ?: sortedMapOf<String,ScriptValue>().also { data.variables = it }
                        vars[name] = value
                    }
                    out[unit.unitId] = table.overlay(unit)?.variables?.get(name)?.formatForText() ?: "0"
                } else apply(table, unit, cmd.kind, cmd.clear, cmd.options, step)
                affected.add(unit.unitId)
                SubWorldStateMount.syncMounted(state)
            }
        }
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, cmd, step, affectedUnitIds = affected, generated = out)
    }
}

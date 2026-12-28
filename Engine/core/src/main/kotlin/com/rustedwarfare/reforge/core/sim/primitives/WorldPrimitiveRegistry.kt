package com.rustedwarfare.reforge.core.sim.primitives

/**
 * Single-source authoritative metadata catalog for all 6-domain [WorldPrimitives] commands
 * (`ADR-031 §4` / `ENG-P040-004`).
 *
 * Shared directly by:
 * 1. [WorldPrimitiveParser] (bidirectional verb parity guard),
 * 2. `.rwcmd` compiler command validation (`core.sim.script`), and
 * 3. `defs/std.rwh` single-source header export (`RwhExporter`).
 */
data class WorldPrimitiveSignature(
    val verb: String,
    val domain: String,
    val syntax: String,
    val summary: String,
    val richTextArgIndex: Int? = null,
)

object WorldPrimitiveRegistry {
    const val DOMAIN_UNITS: String = "units"
    const val DOMAIN_WORLD: String = "world"
    const val DOMAIN_TACTICS: String = "tactics"
    const val DOMAIN_RULES: String = "rules"
    const val DOMAIN_PRESENTATION: String = "presentation"
    const val DOMAIN_DEBUG: String = "debug"

    /** Ordered, deterministic registry of every world primitive command verb and its syntax. */
    val SIGNATURES: List<WorldPrimitiveSignature> = listOf(
        WorldPrimitiveSignature(
            verb = "spawn",
            domain = DOMAIN_UNITS,
            syntax = "spawn <typeId> <@[world:]obj|[world] x y> <owner> [heading=<deg>] [state=ready|damaged] [hp_ratio=<0..1>] [tag=<tag>...] [neutral_group=<id>] [stat options...]",
            summary = "Spawn at coordinates or inside a map object. Optional height=<offset> sets entry height.",
        ),
        WorldPrimitiveSignature(
            verb = "spawn-batch",
            domain = DOMAIN_UNITS,
            syntax = "spawn-batch <typeId> <x> <y> <owner> <count> [spacing=<px>]",
            summary = "Legacy sandbox helper spawning multiple units in a row.",
        ),
        WorldPrimitiveSignature(
            verb = "destroy",
            domain = DOMAIN_UNITS,
            syntax = "destroy <unitId|@e[...]>",
            summary = "Destroy matching units through standard combat destruction with wreckage.",
        ),
        WorldPrimitiveSignature(
            verb = "remove",
            domain = DOMAIN_UNITS,
            syntax = "remove <unitId|@e[...]>",
            summary = "Silently erase matching units (honors rule protect_remove dynamically).",
        ),
        WorldPrimitiveSignature(
            verb = "damage",
            domain = DOMAIN_UNITS,
            syntax = "damage <unitId|@e[...]> <amount> [source=<playerId|neutral_passive|neutral_hostile>]",
            summary = "Apply authoritative damage (provokes neutral_passive when sourced).",
        ),
        WorldPrimitiveSignature(
            verb = "heal",
            domain = DOMAIN_UNITS,
            syntax = "heal <unitId|@e[...]> <amount>",
            summary = "Restore health on matching units up to max HP.",
        ),
        WorldPrimitiveSignature(
            verb = "health",
            domain = DOMAIN_UNITS,
            syntax = "health <unitId|@e[...]> <+delta|-delta>",
            summary = "Adjust health on matching units by a signed delta.",
        ),
        WorldPrimitiveSignature(
            verb = "owner",
            domain = DOMAIN_UNITS,
            syntax = "owner <unitId|@e[...]> <playerId|neutral_passive|neutral_hostile>",
            summary = "Transfer ownership of matching units.",
        ),
        WorldPrimitiveSignature(
            verb = "tag",
            domain = DOMAIN_UNITS,
            syntax = "tag <add|remove> <unitId|@e[...]> <tag>",
            summary = "Add or remove a tag on matching units or on a player with player=<id>.",
        ),
        WorldPrimitiveSignature(
            verb = "tp",
            domain = DOMAIN_WORLD,
            syntax = "tp <unitId|@e[...]> <@[world:]obj|[world] x y> [deadzone=<tiles>]",
            summary = "Queue step-end transfer (same or cross sub-world) with deadzone lock.",
        ),
        WorldPrimitiveSignature(
            verb = "zone",
            domain = DOMAIN_WORLD,
            syntax = "zone <unlock|lock> <@[world:]region>",
            summary = "Atomically unlock or lock a playable battlefield zone at step end.",
        ),
        WorldPrimitiveSignature(
            verb = "tile",
            domain = DOMAIN_WORLD,
            syntax = "tile set <@[world:]region|[world:]col row> <ground|details|details2|items>=<tileset:localId|tileset:col,row|clear> ... [on_conflict=reject|push|destroy] [semantics=<flags>]",
            summary = "Mutate map tiles with conflict resolution and incremental chunk rebuild.",
        ),
        WorldPrimitiveSignature(
            verb = "order",
            domain = DOMAIN_TACTICS,
            syntax = "order <unitId|@e[...]> <move|attack-move|patrol|guard|stop> [x y|@[world:]obj|unitId]",
            summary = "Dispatch authoritative tactical orders grouped by sub-world and owner.",
        ),
        WorldPrimitiveSignature(
            verb = "credits",
            domain = DOMAIN_RULES,
            syntax = "credits <playerId> <+delta|-delta>",
            summary = "Adjust credits by a signed delta or use set=<balance> to replace the balance.",
        ),
        WorldPrimitiveSignature(
            verb = "ally",
            domain = DOMAIN_RULES,
            syntax = "ally <playerA> <playerB> <allied|hostile>",
            summary = "Dynamically toggle alliance between seats or teams at runtime.",
        ),
        WorldPrimitiveSignature(
            verb = "rule",
            domain = DOMAIN_RULES,
            syntax = "rule <protect_remove|disableAi|forbid_build> ...",
            summary = "Configure runtime match rules (delete protection, AI toggle, build bans).",
        ),
        WorldPrimitiveSignature(
            verb = "outcome",
            domain = DOMAIN_RULES,
            syntax = "outcome <victory|defeat|draw> [team:<id>|player:<id>]",
            summary = "Authoritatively finish the match with the specified outcome.",
        ),
        WorldPrimitiveSignature(
            verb = "camera",
            domain = DOMAIN_PRESENTATION,
            syntax = "camera <locate|pan|follow|activate> ...",
            summary = "Drive 3D cross-subworld camera transitions, follow, or activate camera object.",
        ),
        WorldPrimitiveSignature(
            verb = "msg",
            domain = DOMAIN_PRESENTATION,
            syntax = "msg <all|team:id|player:id> \"<richText>\" [channel=feed|banner] [duration=<time>]",
            summary = "Send pre-segmented rich text to the message feed or tactical banner.",
            richTextArgIndex = 2,
        ),
        WorldPrimitiveSignature(
            verb = "objective",
            domain = DOMAIN_PRESENTATION,
            syntax = "objective <set <id> <active|completed|failed> \"<richText>\"|clear <id|*>>",
            summary = "Manage ordered authoritative objectives docked at top_left.",
            richTextArgIndex = 4,
        ),
        WorldPrimitiveSignature(
            verb = "text",
            domain = DOMAIN_PRESENTATION,
            syntax = "text <world|screen|unit> <set|clear> ...",
            summary = "Create, update in-place, or clear map, screen or unit text.",
        ),
        WorldPrimitiveSignature(
            verb = "stat", domain = DOMAIN_UNITS,
            syntax = "stat <set|clear> <target> [patch=<id>] [duration=<time>] [options]",
            summary = "Replace or remove a named instance patch.",
        ),
        WorldPrimitiveSignature(
            verb = "trait", domain = DOMAIN_UNITS,
            syntax = "trait <set|clear> <target> [options]",
            summary = "Assign passive behavior to a unit.",
        ),
        WorldPrimitiveSignature(
            verb = "uvar", domain = DOMAIN_DEBUG,
            syntax = "uvar <get|set> <target> <key> [value]",
            summary = "Inspect or change an individual unit variable.",
        ),
        WorldPrimitiveSignature(
            verb = "marker",
            domain = DOMAIN_PRESENTATION,
            syntax = "marker <area|unit> set <id> <target> <rect|circle|arrow> [options] | marker clear <id|*>",
            summary = "Highlight a region or track a unit with optional edge and minimap indicators.",
        ),
        WorldPrimitiveSignature(
            verb = "sfx",
            domain = DOMAIN_PRESENTATION,
            syntax = "sfx play <sound> [at=<target|x y>] [audience=...] [volume=0..2]",
            summary = "Play a global or spatial cue for authorized listeners.",
        ),
        WorldPrimitiveSignature(
            verb = "button",
            domain = DOMAIN_PRESENTATION,
            syntax = "button <world|screen> set <id> <target> <text> [options] | button <enable|disable|clear> <id|*>",
            summary = "Register or control a player-operated campaign button.",
        ),
        WorldPrimitiveSignature(
            verb = "world",
            domain = DOMAIN_WORLD,
            syntax = "world <select allow|select revoke|select set|sleep|wake|destroy> <worldIds> [options]",
            summary = "Control per-seat access to stages, pause and resume them or retire one permanently.",
        ),
        WorldPrimitiveSignature(
            verb = "trigger",
            domain = DOMAIN_DEBUG,
            syntax = "trigger <list|fire|enable|disable> [triggerId]",
            summary = "Inspect or manually control script triggers in developer mode.",
        ),
        WorldPrimitiveSignature(
            verb = "help",
            domain = DOMAIN_DEBUG,
            syntax = "help",
            summary = "Display available developer console commands.",
        ),
    )

    val SUPPORTED_VERBS: Set<String> = SIGNATURES.mapTo(LinkedHashSet()) { it.verb }

    private val byVerb: Map<String, WorldPrimitiveSignature> = SIGNATURES.associateBy { it.verb }

    fun find(verb: String): WorldPrimitiveSignature? = byVerb[verb]
}
